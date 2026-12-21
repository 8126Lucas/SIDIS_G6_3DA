package com.sidis.aircraftservice.infrastructure.resilience;

import com.sidis.aircraftservice.infrastructure.client.FlightRestClientService;
import com.sidis.aircraftservice.infrastructure.client.RouteClient;
import com.sidis.aircraftservice.infrastructure.client.RouteRestClientService;
import com.sidis.aircraftservice.infrastructure.grpc.EurekaGrpcChannelManager;
import com.sidis.aircraftservice.infrastructure.grpc.RouteGrpcAdapter;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.PropertySource;
import org.springframework.http.MediaType;
import org.springframework.retry.annotation.EnableRetry;
import org.springframework.retry.backoff.Sleeper;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RouteCircuitBreakerTest {
    @TestConfiguration(proxyBeanMethods = false)
    @EnableRetry
    @PropertySource("classpath:application.properties")
    @Import({RouteGrpcAdapter.class, RouteRestClientService.class, FlightRestClientService.class})
    static class Clients {}

    private final EurekaGrpcChannelManager channels = mock(EurekaGrpcChannelManager.class);
    private final RestClient.Builder builder = RestClient.builder();
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class, CircuitBreakerAutoConfiguration.class))
            .withUserConfiguration(Clients.class)
            .withBean(EurekaGrpcChannelManager.class, () -> channels)
            .withBean(RestClient.Builder.class, () -> builder)
            .withBean(Sleeper.class, () -> delay -> {});

    @Test
    void recoveredRestCallCountsAsOneSuccess() {
        var server = MockRestServiceServer.bindTo(builder).build();
        var flights = requestTo("http://flight-service/api/flights");
        server.expect(ExpectedCount.times(2), flights).andRespond(withServerError());
        server.expect(flights).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        runner.run(context -> {
            assertTrue(context.getBean(FlightRestClientService.class).getAllFlights().isEmpty());
            var metrics = context.getBean(CircuitBreakerRegistry.class).circuitBreaker("flightRest").getMetrics();
            assertEquals(1, metrics.getNumberOfSuccessfulCalls());
            assertEquals(0, metrics.getNumberOfFailedCalls());
            server.verify();
        });
    }

    @Test
    void countsOneFailureAfterRetriesAndKeepsRestAvailableWhileGrpcIsOpen() {
        when(channels.getChannel("route-service")).thenThrow(Status.UNAVAILABLE.asRuntimeException());
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://route-service/api/routes/aircraft/CS-TQB"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

        runner.run(context -> {
            var client = context.getBean(RouteClient.class);
            var registry = context.getBean(CircuitBreakerRegistry.class);
            var grpc = registry.circuitBreaker("routeGrpc");
            assertEquals(45f, grpc.getCircuitBreakerConfig().getFailureRateThreshold());
            assertThrows(StatusRuntimeException.class, client::getAllRoutes);
            assertEquals(1, grpc.getMetrics().getNumberOfFailedCalls());

            grpc.transitionToOpenState();
            assertThrows(CallNotPermittedException.class, () -> client.getRouteById(1L));
            verify(channels, times(3)).getChannel("route-service");
            assertTrue(client.getRoutesByAircraft("CS-TQB").isEmpty());
            assertEquals(1, registry.circuitBreaker("routeRest").getMetrics().getNumberOfSuccessfulCalls());
            server.verify();
        });
    }

    @Test
    void missingRouteAndInvalidArgumentDoNotCountAsOutages() {
        runner.run(context -> {
            var client = context.getBean(RouteClient.class);
            doThrow(Status.NOT_FOUND.asRuntimeException()).when(channels).getChannel("route-service");
            assertThrows(NoSuchElementException.class, () -> client.getRouteById(999L));
            doThrow(Status.INVALID_ARGUMENT.asRuntimeException()).when(channels).getChannel("route-service");
            assertThrows(StatusRuntimeException.class, () -> client.getRouteById(-1L));
            var grpc = context.getBean(CircuitBreakerRegistry.class).circuitBreaker("routeGrpc");
            assertEquals(0, grpc.getMetrics().getNumberOfFailedCalls());
        });
    }
}

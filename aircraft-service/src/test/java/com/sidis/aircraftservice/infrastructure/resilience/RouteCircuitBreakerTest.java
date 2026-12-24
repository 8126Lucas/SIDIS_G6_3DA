package com.sidis.aircraftservice.infrastructure.resilience;

import com.sidis.aircraftservice.exceptions.GlobalExceptionHandler;
import com.sidis.aircraftservice.infrastructure.client.FlightRestClientService;
import com.sidis.aircraftservice.infrastructure.client.RouteClient;
import com.sidis.aircraftservice.infrastructure.client.RouteRestClientService;
import com.sidis.aircraftservice.infrastructure.grpc.BearerTokenClientInterceptor;
import com.sidis.aircraftservice.infrastructure.grpc.EurekaGrpcChannelManager;
import com.sidis.aircraftservice.infrastructure.grpc.RouteGrpcAdapter;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import io.github.resilience4j.springboot3.bulkhead.autoconfigure.BulkheadAutoConfiguration;
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration;
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.PropertySource;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.NoSuchElementException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RouteCircuitBreakerTest {
    @TestConfiguration(proxyBeanMethods = false)
    @PropertySource("classpath:application.properties")
    @Import({RouteGrpcAdapter.class, RouteRestClientService.class, FlightRestClientService.class})
    static class Clients {}

    private final EurekaGrpcChannelManager channels = mock(EurekaGrpcChannelManager.class);
    private final RestClient.Builder builder = RestClient.builder();
    private final ApplicationContextRunner clients = new ApplicationContextRunner()
            .withInitializer(ctx -> ctx.getBeanFactory().setConversionService(ApplicationConversionService.getSharedInstance()))
            .withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class,
                    BulkheadAutoConfiguration.class, CircuitBreakerAutoConfiguration.class, RetryAutoConfiguration.class))
            .withPropertyValues("resilience4j.retry.configs.default.wait-duration=10ms")
            .withUserConfiguration(Clients.class)
            .withBean(RestClient.Builder.class, () -> builder);
    private final ApplicationContextRunner runner = clients.withBean(EurekaGrpcChannelManager.class, () -> channels);

    @Test
    void fullGrpcBulkheadLeavesRestUsableAndDoesNotCountAsADownstreamFailure() {
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://route-service/api/routes/aircraft/CS-TQB"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        runner.withPropertyValues("resilience4j.bulkhead.instances.routeGrpc.max-concurrent-calls=1")
                .run(context -> {
                    var client = context.getBean(RouteClient.class);
                    var grpc = context.getBean(BulkheadRegistry.class).bulkhead("routeGrpc");
                    grpc.acquirePermission();
                    try {
                        assertThrows(BulkheadFullException.class, client::getAllRoutes);
                        verifyNoInteractions(channels);
                        var circuit = context.getBean(CircuitBreakerRegistry.class).circuitBreaker("routeGrpc");
                        assertEquals(0, circuit.getMetrics().getNumberOfBufferedCalls());
                        assertTrue(client.getRoutesByAircraft("CS-TQB").isEmpty());
                    } finally {
                        grpc.releasePermission();
                    }
                    server.verify();
                });
    }

    @Test
    void retriesEmptyDiscoveryButNotMissingGrpcPort() {
        var discovery = mock(DiscoveryClient.class);
        var manager = new EurekaGrpcChannelManager(discovery, mock(BearerTokenClientInterceptor.class),
                mock(SslBundles.class), "", ObservationRegistry.NOOP);
        when(discovery.getInstances("route-service")).thenReturn(List.of());
        clients.withBean(EurekaGrpcChannelManager.class, () -> manager).run(context -> {
            var client = context.getBean(RouteClient.class);
            var unavailable = assertThrows(StatusRuntimeException.class, client::getAllRoutes);
            assertEquals(Status.Code.UNAVAILABLE, unavailable.getStatus().getCode());
            var response = new GlobalExceptionHandler().handleGrpc(unavailable, new MockHttpServletRequest());
            assertEquals(503, response.getStatusCode().value());
            verify(discovery, times(2)).getInstances("route-service");

            when(discovery.getInstances("route-service")).thenReturn(List.of(mock(ServiceInstance.class)));
            assertThrows(IllegalStateException.class, client::getAllRoutes);
            verify(discovery, times(3)).getInstances("route-service");
        });
    }

    @Test
    void recoveredRestCallCountsAsOneSuccess() {
        var server = MockRestServiceServer.bindTo(builder).build();
        var flights = requestTo("http://flight-service/api/flights");
        server.expect(flights).andRespond(withServerError());
        server.expect(flights).andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        runner.run(context -> {
            assertTrue(context.getBean(FlightRestClientService.class).getAllFlights().isEmpty());
            var retry = context.getBean(RetryRegistry.class).retry("flightRest");
            assertEquals(1, retry.getMetrics().getNumberOfSuccessfulCallsWithRetryAttempt());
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
            assertEquals(16, grpc.getCircuitBreakerConfig().getSlidingWindowSize());
            assertThrows(StatusRuntimeException.class, client::getAllRoutes);
            assertEquals(1, grpc.getMetrics().getNumberOfFailedCalls());

            grpc.transitionToOpenState();
            assertThrows(CallNotPermittedException.class, () -> client.getRouteById(1L));
            verify(channels, times(2)).getChannel("route-service");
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
            verify(channels).getChannel("route-service");
            doThrow(Status.INVALID_ARGUMENT.asRuntimeException()).when(channels).getChannel("route-service");
            assertThrows(StatusRuntimeException.class, () -> client.getRouteById(-1L));
            verify(channels, times(2)).getChannel("route-service");
            var grpc = context.getBean(CircuitBreakerRegistry.class).circuitBreaker("routeGrpc");
            assertEquals(0, grpc.getMetrics().getNumberOfFailedCalls());
        });
    }
}

package com.sidis.maintenanceservice.infrastructure.resilience;

import com.sidis.maintenanceservice.infrastructure.client.AircraftClient;
import com.sidis.maintenanceservice.infrastructure.client.AircraftRestClientService;
import com.sidis.maintenanceservice.infrastructure.grpc.AircraftGrpcAdapter;
import com.sidis.maintenanceservice.infrastructure.grpc.EurekaGrpcChannelManager;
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
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AircraftCircuitBreakerTest {
    @TestConfiguration(proxyBeanMethods = false)
    @EnableRetry
    @PropertySource("classpath:application.properties")
    @Import({AircraftGrpcAdapter.class, AircraftRestClientService.class})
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
    void countsOneFailureAfterRetriesAndKeepsRestAvailableWhileGrpcIsOpen() {
        when(channels.getChannel("aircraft-service")).thenThrow(Status.DEADLINE_EXCEEDED.asRuntimeException());
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://aircraft-service/api/hangar/aircraft?size=1000"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

        runner.run(context -> {
            var client = context.getBean(AircraftClient.class);
            var registry = context.getBean(CircuitBreakerRegistry.class);
            var grpc = registry.circuitBreaker("aircraftGrpc");
            assertEquals(45f, grpc.getCircuitBreakerConfig().getFailureRateThreshold());
            assertThrows(StatusRuntimeException.class, () -> client.findAircraftByRegistration("CS-TQB"));
            assertEquals(1, grpc.getMetrics().getNumberOfFailedCalls());

            grpc.transitionToOpenState();
            assertThrows(CallNotPermittedException.class, () -> client.findAircraftModelNameByRegistrationNumber("CS-TQB"));
            verify(channels, times(3)).getChannel("aircraft-service");
            assertTrue(client.findAll().isEmpty());
            assertEquals(1, registry.circuitBreaker("aircraftRest").getMetrics().getNumberOfSuccessfulCalls());
            server.verify();
        });
    }

    @Test
    void missingAircraftPreservesTheEmptyModelNameAndCountsOnce() {
        when(channels.getChannel("aircraft-service")).thenThrow(Status.NOT_FOUND.asRuntimeException());
        runner.run(context -> {
            var client = context.getBean(AircraftClient.class);
            assertEquals("", client.findAircraftModelNameByRegistrationNumber("CS-MISSING"));
            var grpc = context.getBean(CircuitBreakerRegistry.class).circuitBreaker("aircraftGrpc");
            assertEquals(1, grpc.getMetrics().getNumberOfSuccessfulCalls());
            assertEquals(0, grpc.getMetrics().getNumberOfFailedCalls());
        });
    }
}

package com.sidis.maintenanceservice.infrastructure.resilience;

import com.sidis.maintenanceservice.infrastructure.client.AircraftClient;
import com.sidis.maintenanceservice.infrastructure.client.AircraftRestClientService;
import com.sidis.maintenanceservice.infrastructure.grpc.AircraftGrpcAdapter;
import com.sidis.maintenanceservice.infrastructure.grpc.BearerTokenClientInterceptor;
import com.sidis.maintenanceservice.infrastructure.grpc.EurekaGrpcChannelManager;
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
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AircraftCircuitBreakerTest {
    @TestConfiguration(proxyBeanMethods = false)
    @PropertySource("classpath:application.properties")
    @Import({AircraftGrpcAdapter.class, AircraftRestClientService.class})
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
    void retriesEmptyDiscoveryButNotMissingGrpcPort() {
        var discovery = mock(DiscoveryClient.class);
        var manager = new EurekaGrpcChannelManager(discovery, mock(BearerTokenClientInterceptor.class),
                mock(SslBundles.class), "", ObservationRegistry.NOOP);
        when(discovery.getInstances("aircraft-service")).thenReturn(List.of());
        clients.withBean(EurekaGrpcChannelManager.class, () -> manager).run(context -> {
            var client = context.getBean(AircraftClient.class);
            var unavailable = assertThrows(StatusRuntimeException.class, () -> client.findAircraftByRegistration("CS-TQB"));
            assertEquals(Status.Code.UNAVAILABLE, unavailable.getStatus().getCode());
            verify(discovery, times(2)).getInstances("aircraft-service");

            when(discovery.getInstances("aircraft-service")).thenReturn(List.of(mock(ServiceInstance.class)));
            assertThrows(IllegalStateException.class, () -> client.findAircraftByRegistration("CS-TQB"));
            verify(discovery, times(3)).getInstances("aircraft-service");
        });
    }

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
            assertEquals(16, grpc.getCircuitBreakerConfig().getSlidingWindowSize());
            assertThrows(StatusRuntimeException.class, () -> client.findAircraftByRegistration("CS-TQB"));
            var retry = context.getBean(RetryRegistry.class).retry("aircraftGrpc");
            assertEquals(1, retry.getMetrics().getNumberOfFailedCallsWithRetryAttempt());
            assertEquals(1, grpc.getMetrics().getNumberOfFailedCalls());

            grpc.transitionToOpenState();
            assertThrows(CallNotPermittedException.class, () -> client.findAircraftModelNameByRegistrationNumber("CS-TQB"));
            verify(channels, times(2)).getChannel("aircraft-service");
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
            verify(channels).getChannel("aircraft-service");
            var grpc = context.getBean(CircuitBreakerRegistry.class).circuitBreaker("aircraftGrpc");
            assertEquals(1, grpc.getMetrics().getNumberOfSuccessfulCalls());
            assertEquals(0, grpc.getMetrics().getNumberOfFailedCalls());
        });
    }
}

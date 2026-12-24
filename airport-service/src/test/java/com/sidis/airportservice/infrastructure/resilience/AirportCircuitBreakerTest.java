package com.sidis.airportservice.infrastructure.resilience;

import com.sidis.airportservice.Airport.infrastructure.client.RouteRestClientService;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import io.github.resilience4j.springboot3.bulkhead.autoconfigure.BulkheadAutoConfiguration;
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration;
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.PropertySource;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import static io.github.resilience4j.circuitbreaker.CircuitBreaker.State.*;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class AirportCircuitBreakerTest {
    @TestConfiguration(proxyBeanMethods = false)
    @Import(RouteRestClientService.class)
    @PropertySource("classpath:application.properties")
    static class Clients {}

    @Test
    void ignoresClientErrorsAndClosesAfterThreeSuccessfulProbes() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var routesUrl = requestTo("http://route-service/api/routes");
        server.expect(routesUrl).andRespond(withBadRequest());
        server.expect(times(3), routesUrl).andRespond(withSuccess());

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class,
                        BulkheadAutoConfiguration.class, CircuitBreakerAutoConfiguration.class, RetryAutoConfiguration.class))
                .withPropertyValues("resilience4j.retry.configs.default.wait-duration=10ms")
                .withUserConfiguration(Clients.class)
                .withBean("globalLoadBalancedBuilder", RestClient.Builder.class, () -> builder)
                .withPropertyValues("resilience4j.circuitbreaker.instances.routeRest.wait-duration-in-open-state=50ms")
                .run(context -> {
                    var routes = context.getBean(RouteRestClientService.class);
                    var circuit = context.getBean(CircuitBreakerRegistry.class).circuitBreaker("routeRest");
                    assertEquals(45f, circuit.getCircuitBreakerConfig().getFailureRateThreshold());
                    assertEquals(16, circuit.getCircuitBreakerConfig().getSlidingWindowSize());
                    assertThrows(HttpClientErrorException.class, routes::getRoutes);
                    var retry = context.getBean(RetryRegistry.class).retry("routeRest");
                    assertEquals(1, retry.getMetrics().getNumberOfFailedCallsWithoutRetryAttempt());
                    assertEquals(0, circuit.getMetrics().getNumberOfBufferedCalls());

                    circuit.transitionToOpenState();
                    await().ignoreException(CallNotPermittedException.class).until(() -> routes.getRoutes().isEmpty());
                    assertEquals(HALF_OPEN, circuit.getState());
                    routes.getRoutes();
                    assertEquals(HALF_OPEN, circuit.getState());
                    routes.getRoutes();
                    assertEquals(CLOSED, circuit.getState());
                    server.verify();
                });
    }
}

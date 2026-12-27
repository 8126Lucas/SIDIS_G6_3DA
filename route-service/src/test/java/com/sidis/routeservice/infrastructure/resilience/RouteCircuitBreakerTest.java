package com.sidis.routeservice.infrastructure.resilience;

import com.sidis.routeservice.Route.infrastructure.client.AircraftRestClientService;
import com.sidis.routeservice.Route.infrastructure.client.AirportRestClientService;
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
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.SocketTimeoutException;

import static io.github.resilience4j.circuitbreaker.CircuitBreaker.State.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class RouteCircuitBreakerTest {
    @TestConfiguration(proxyBeanMethods = false)
    @Import({AirportRestClientService.class, AircraftRestClientService.class})
    @PropertySource("classpath:application.properties")
    static class Clients {}

    @Test
    void failingProbesReopenOnlyTheAirportCircuit() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var airportUrl = requestTo("http://airport-service/api/airports/OPO");
        server.expect(times(4), airportUrl).andRespond(withException(new SocketTimeoutException()));
        server.expect(airportUrl).andRespond(withSuccess());
        server.expect(requestTo("http://aircraft-service/api/hangar/aircraft/CS-TQB"))
                .andRespond(withResourceNotFound());

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class,
                        BulkheadAutoConfiguration.class, CircuitBreakerAutoConfiguration.class, RetryAutoConfiguration.class))
                .withPropertyValues("resilience4j.retry.configs.default.wait-duration=10ms")
                .withUserConfiguration(Clients.class)
                .withBean("globalLoadBalancedBuilder", RestClient.Builder.class, () -> builder)
                .run(context -> {
                    var registry = context.getBean(CircuitBreakerRegistry.class);
                    var circuit = registry.circuitBreaker("airportRest");
                    assertEquals(45f, circuit.getCircuitBreakerConfig().getFailureRateThreshold());
                    assertEquals(16, circuit.getCircuitBreakerConfig().getSlidingWindowSize());
                    var airports = context.getBean(AirportRestClientService.class);
                    circuit.transitionToOpenState();
                    circuit.transitionToHalfOpenState();
                    for (int i = 0; i < 2; i++) {
                        assertThrows(ResourceAccessException.class, () -> airports.findAirportByIataCode("OPO"));
                    }
                    assertEquals(HALF_OPEN, circuit.getState());
                    var retry = context.getBean(RetryRegistry.class).retry("airportRest");
                    assertEquals(2, retry.getMetrics().getNumberOfFailedCallsWithRetryAttempt());
                    airports.findAirportByIataCode("OPO");
                    assertEquals(OPEN, circuit.getState());
                    var aircraft = context.getBean(AircraftRestClientService.class);
                    assertTrue(aircraft.findAircraftByRegistration("CS-TQB").isEmpty());
                    assertEquals(1, registry.circuitBreaker("aircraftRest").getMetrics().getNumberOfSuccessfulCalls());
                    server.verify();
                });
    }
}

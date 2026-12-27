package com.sidis.flightservice.infrastructure.resilience;

import com.sidis.flightservice.Flight.infrastructure.client.AircraftRestClientService;
import com.sidis.flightservice.Flight.infrastructure.client.AirportRestClientService;
import com.sidis.flightservice.Flight.infrastructure.client.RouteRestClientService;
import com.sidis.flightservice.Flight.infrastructure.client.route.UpdateRouteRequest;
import com.sidis.flightservice.exceptions.DomainException;
import com.sidis.flightservice.exceptions.GlobalExceptionHandler;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.retry.RetryRegistry;
import io.github.resilience4j.spring6.bulkhead.configure.BulkheadAspect;
import io.github.resilience4j.spring6.circuitbreaker.configure.CircuitBreakerAspect;
import io.github.resilience4j.spring6.retry.configure.RetryAspect;
import io.github.resilience4j.springboot3.bulkhead.autoconfigure.BulkheadAutoConfiguration;
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration;
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.PropertySource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static io.github.resilience4j.circuitbreaker.CircuitBreaker.State.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class FlightCircuitBreakerTest {
    @TestConfiguration(proxyBeanMethods = false)
    @PropertySource("classpath:application.properties")
    @Import({RouteRestClientService.class, AircraftRestClientService.class, AirportRestClientService.class})
    static class Clients {}

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class,
                    BulkheadAutoConfiguration.class, CircuitBreakerAutoConfiguration.class, RetryAutoConfiguration.class))
            .withPropertyValues("resilience4j.retry.configs.default.wait-duration=10ms")
            .withUserConfiguration(Clients.class)
            .withBean("globalLoadBalancedBuilder", RestClient.Builder.class, () -> builder);

    @Test
    void circuitWrapsRetryAndEachAttemptAcquiresItsOwnPermit() {
        runner.run(context -> {
            assertEquals(100, context.getBean(CircuitBreakerAspect.class).getOrder());
            assertEquals(200, context.getBean(RetryAspect.class).getOrder());
            assertEquals(300, context.getBean(BulkheadAspect.class).getOrder());
        });
    }

    @Test
    void circuitIgnoresInitial503WhenTheRetryFindsTheBulkheadFull() {
        server.expect(requestTo("http://airport-service/api/airports/OPO"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        runner.withPropertyValues("resilience4j.bulkhead.instances.airportRest.max-concurrent-calls=1")
                .run(context -> {
                    var airports = context.getBean(AirportRestClientService.class);
                    var bulkhead = context.getBean(BulkheadRegistry.class).bulkhead("airportRest");
                    var retry = context.getBean(RetryRegistry.class).retry("airportRest");
                    var circuit = context.getBean(CircuitBreakerRegistry.class).circuitBreaker("airportRest");
                    // Simulate another caller taking the released permit during backoff.
                    retry.getEventPublisher().onRetry(event -> bulkhead.acquirePermission());
                    try {
                        assertThrows(BulkheadFullException.class, () -> airports.findAirportByIataCode("OPO"));
                        assertEquals(0, circuit.getMetrics().getNumberOfBufferedCalls());
                        server.verify();
                    } finally {
                        bulkhead.releasePermission();
                    }
                });
    }

    @Test
    void saturatedAirportRejectsImmediatelyWithoutRetryOrCircuitFailureAndLeavesAircraftAvailable() {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        server.expect(requestTo("http://airport-service/api/airports/OPO")).andRespond(request -> {
            entered.countDown();
            try {
                assertTrue(release.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new AssertionError(ex);
            }
            return withSuccess().createResponse(request);
        });
        server.expect(requestTo("http://aircraft-service/api/hangar/aircraft"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        runner.withPropertyValues("resilience4j.bulkhead.instances.airportRest.max-concurrent-calls=1")
                .run(context -> {
                    var airports = context.getBean(AirportRestClientService.class);
                    var mvc = MockMvcBuilders.standaloneSetup(new AirportLookup(airports))
                            .setControllerAdvice(new GlobalExceptionHandler()).build();
                    var limits = context.getBean(BulkheadRegistry.class);
                    var airport = limits.bulkhead("airportRest");
                    assertEquals(Duration.ZERO, airport.getBulkheadConfig().getMaxWaitDuration());
                    assertEquals(10, limits.bulkhead("aircraftRest").getMetrics().getAvailableConcurrentCalls());
                    try (var pool = Executors.newSingleThreadExecutor()) {
                        var pending = pool.submit(() -> airports.findAirportByIataCode("OPO"));
                        try {
                            assertTrue(entered.await(5, TimeUnit.SECONDS));
                            assertEquals(0, airport.getMetrics().getAvailableConcurrentCalls());
                            mvc.perform(get("/lookup")).andExpect(status().isServiceUnavailable())
                                    .andExpect(jsonPath("$.status").value(503));
                            var circuit = context.getBean(CircuitBreakerRegistry.class).circuitBreaker("airportRest");
                            assertEquals(0, circuit.getMetrics().getNumberOfBufferedCalls());
                            var retry = context.getBean(RetryRegistry.class).retry("airportRest");
                            assertEquals(0, retry.getMetrics().getNumberOfFailedCallsWithRetryAttempt());
                            assertTrue(context.getBean(AircraftRestClientService.class).findAll().isEmpty());
                        } finally {
                            release.countDown();
                        }
                        pending.get(5, TimeUnit.SECONDS);
                        assertEquals(1, airport.getMetrics().getAvailableConcurrentCalls());
                    }
                    server.verify();
                });
    }

    @Test
    void exhaustedDownstreamFailuresReturn503ButLocalStateConflictsStillReturn409() {
        var url = requestTo("http://airport-service/api/airports/OPO");
        server.expect(times(2), url).andRespond(withServerError());
        server.expect(times(2), url).andRespond(withException(new SocketTimeoutException()));
        server.expect(times(2), url).andRespond(request -> {
            throw new RestClientException("body", new SocketTimeoutException());
        });
        server.expect(times(2), url).andRespond(request -> {
            throw new IllegalStateException("No instances available for airport-service");
        });
        server.expect(url).andRespond(request -> { throw new IllegalStateException("invalid state"); });

        runner.run(context -> {
            var airports = context.getBean(AirportRestClientService.class);
            var mvc = MockMvcBuilders.standaloneSetup(new AirportLookup(airports))
                    .setControllerAdvice(new GlobalExceptionHandler()).build();
            for (int i = 0; i < 4; i++) {
                mvc.perform(get("/lookup")).andExpect(status().isServiceUnavailable())
                        .andExpect(jsonPath("$.status").value(503))
                        .andExpect(jsonPath("$.message").value("A required service is temporarily unavailable."));
            }
            var limits = context.getBean(BulkheadRegistry.class).bulkhead("airportRest");
            assertEquals(10, limits.getMetrics().getAvailableConcurrentCalls());
            mvc.perform(get("/lookup")).andExpect(status().isConflict());
            server.verify();
        });
    }

    @ParameterizedTest
    @CsvSource({
            "500, 2, 503",
            "501, 1, 500",
            "502, 2, 503",
            "503, 2, 503",
            "504, 2, 503",
            "505, 1, 500"
    })
    void onlyTransientServerErrorsAreRetriedAndMappedTo503(int downstreamStatus, int attempts, int responseStatus) {
        server.expect(times(attempts), requestTo("http://airport-service/api/airports/OPO"))
                .andRespond(withStatus(HttpStatus.valueOf(downstreamStatus)));
        runner.run(context -> {
            var airports = context.getBean(AirportRestClientService.class);
            MockMvcBuilders.standaloneSetup(new AirportLookup(airports))
                    .setControllerAdvice(new GlobalExceptionHandler()).build()
                    .perform(get("/lookup"))
                    .andExpect(status().is(responseStatus))
                    .andExpect(jsonPath("$.status").value(responseStatus));
            server.verify();
        });
    }

    @Test
    void opensAtEightFailuresInSixteenAndBlocksOnlyTheFailedDependency() {
        String url = "http://route-service/api/routes/1";
        server.expect(times(9), requestTo(url)).andRespond(withSuccess());
        server.expect(times(16), requestTo(url)).andRespond(withServerError());
        server.expect(requestTo("http://aircraft-service/api/hangar/aircraft"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));

        runner.run(context -> {
            var routes = context.getBean(RouteRestClientService.class);
            var registry = context.getBean(CircuitBreakerRegistry.class);
            var circuit = registry.circuitBreaker("routeRest");
            assertEquals(45f, circuit.getCircuitBreakerConfig().getFailureRateThreshold());
            assertEquals(16, circuit.getCircuitBreakerConfig().getMinimumNumberOfCalls());
            assertEquals(16, circuit.getCircuitBreakerConfig().getSlidingWindowSize());
            var retry = context.getBean(RetryRegistry.class).retry("routeRest");
            assertEquals(2, retry.getRetryConfig().getMaxAttempts());
            for (int i = 0; i < 9; i++) {
                routes.findByRouteId(1L);
            }
            for (int i = 0; i < 7; i++) {
                assertThrows(HttpServerErrorException.class, () -> routes.findByRouteId(1L));
            }
            assertEquals(43.75f, circuit.getMetrics().getFailureRate());
            assertEquals(CLOSED, circuit.getState());

            // The oldest success leaves the sliding window.
            assertThrows(HttpServerErrorException.class, () -> routes.findByRouteId(1L));
            assertEquals(50f, circuit.getMetrics().getFailureRate());
            assertEquals(OPEN, circuit.getState());
            assertThrows(CallNotPermittedException.class, routes::getRoutes);
            assertEquals(8, retry.getMetrics().getNumberOfFailedCallsWithRetryAttempt());
            assertEquals(0, retry.getMetrics().getNumberOfFailedCallsWithoutRetryAttempt());
            assertTrue(context.getBean(AircraftRestClientService.class).findAll().isEmpty());
            assertEquals(1, registry.circuitBreaker("aircraftRest").getMetrics().getNumberOfSuccessfulCalls());
            server.verify();
        });
    }

    @Test
    void doesNotRetryRouteUpdatesOnServerErrors() {
        server.expect(requestTo("http://route-service/api/routes/1"))
                .andExpect(method(HttpMethod.PATCH)).andRespond(withServerError());
        runner.run(context -> {
            var routes = context.getBean(RouteRestClientService.class);
            var update = new UpdateRouteRequest("OPO", 1.0, null, null);
            assertThrows(HttpServerErrorException.class, () -> routes.update(1L, update));
            server.verify();
        });
    }

    @Test
    void ignoresBusinessErrorsAndReturns503ForAnOpenCircuit() {
        server.expect(requestTo("http://airport-service/api/airports/OPO")).andRespond(withResourceNotFound());
        runner.run(context -> {
            var airports = context.getBean(AirportRestClientService.class);
            var circuit = context.getBean(CircuitBreakerRegistry.class).circuitBreaker("airportRest");
            assertThrows(DomainException.class, () -> airports.findAirportByIataCode("OPO"));
            assertEquals(0, circuit.getMetrics().getNumberOfBufferedCalls());

            circuit.transitionToOpenState();
            MockMvcBuilders.standaloneSetup(new AirportLookup(airports))
                    .setControllerAdvice(new GlobalExceptionHandler()).build()
                    .perform(get("/lookup"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.status").value(503))
                    .andExpect(jsonPath("$.path").value("/lookup"));
            assertEquals(1, circuit.getMetrics().getNumberOfNotPermittedCalls());
            server.verify();
        });
    }

    @TestComponent
    @RestController
    record AirportLookup(AirportRestClientService airports) {
        @GetMapping("/lookup")
        public Object lookup() {
            return airports.findAirportByIataCode("OPO");
        }
    }
}

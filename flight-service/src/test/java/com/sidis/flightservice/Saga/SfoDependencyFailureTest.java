package com.sidis.flightservice.Saga;

import com.sidis.flightservice.Flight.application.AircraftSearchService;
import com.sidis.flightservice.Flight.infrastructure.FlightRepository;
import com.sidis.flightservice.Flight.infrastructure.client.RouteRestClientService;
import com.sidis.flightservice.Saga.api.SfoSagaController;
import com.sidis.flightservice.Saga.application.SfoSagaOrchestrator;
import com.sidis.flightservice.Saga.infrastructure.SfoSagaRepository;
import com.sidis.flightservice.Saga.infrastructure.messaging.SagaCommandPublisher;
import com.sidis.flightservice.exceptions.GlobalExceptionHandler;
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
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.PropertySource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestClient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.client.ExpectedCount.times;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class SfoDependencyFailureTest {
    @TestConfiguration(proxyBeanMethods = false)
    @PropertySource("classpath:application.properties")
    static class Settings {}

    @Test
    void routeOutageExhaustsTwoAttemptsAndAnOpenCircuitRefusesTheNextSagaBeforeT1() {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(times(2), requestTo("http://route-service/api/routes/10"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(AopAutoConfiguration.class,
                        BulkheadAutoConfiguration.class, CircuitBreakerAutoConfiguration.class, RetryAutoConfiguration.class))
                .withUserConfiguration(Settings.class, RouteRestClientService.class)
                .withPropertyValues("resilience4j.retry.configs.default.wait-duration=10ms")
                .withBean("globalLoadBalancedBuilder", RestClient.Builder.class, () -> builder)
                .run(context -> {
                    var sagas = mock(SfoSagaRepository.class);
                    var flights = mock(FlightRepository.class);
                    var commands = mock(SagaCommandPublisher.class);
                    var events = mock(ApplicationEventPublisher.class);
                    var aircraft = mock(AircraftSearchService.class);
                    var orchestrator = new SfoSagaOrchestrator(sagas, flights, commands, events,
                            context.getBean(RouteRestClientService.class), aircraft);
                    var mvc = MockMvcBuilders.standaloneSetup(new SfoSagaController(orchestrator))
                            .setControllerAdvice(new GlobalExceptionHandler()).build();
                    var circuit = context.getBean(CircuitBreakerRegistry.class).circuitBreaker("routeRest");
                    var retry = context.getBean(RetryRegistry.class).retry("routeRest");

                    assertSchedulingUnavailable(mvc);
                    server.verify();
                    assertEquals(1, retry.getMetrics().getNumberOfFailedCallsWithRetryAttempt());
                    assertEquals(1, circuit.getMetrics().getNumberOfFailedCalls());

                    circuit.transitionToOpenState();
                    assertSchedulingUnavailable(mvc);
                    assertEquals(1, circuit.getMetrics().getNumberOfNotPermittedCalls());
                    server.verify();
                    verifyNoInteractions(aircraft, flights, sagas, commands, events);
                });
    }

    private static void assertSchedulingUnavailable(MockMvc mvc) throws Exception {
        mvc.perform(post("/api/v3/flights").contentType(MediaType.APPLICATION_JSON).content("""
                {
                  "routeId": 10,
                  "aircraftRegistrationNumber": "CS-TQA",
                  "scheduledDeparture": "2027-01-10T10:00:00",
                  "scheduledArrival": "2027-01-10T11:00:00"
                }
                """))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.message").value("A required service is temporarily unavailable."));
    }
}

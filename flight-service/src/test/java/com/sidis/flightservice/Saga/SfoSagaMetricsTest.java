package com.sidis.flightservice.Saga;

import com.sidis.flightservice.Flight.application.AircraftSearchService;
import com.sidis.flightservice.Flight.infrastructure.client.RouteRestClientService;
import com.sidis.flightservice.Flight.infrastructure.client.aircraft.AircraftClientDTO;
import com.sidis.flightservice.Flight.infrastructure.client.route.RouteResponse;
import com.sidis.flightservice.Saga.application.SfoSagaOrchestrator;
import com.sidis.flightservice.Saga.domain.SagaMessage;
import com.sidis.flightservice.Saga.domain.SagaMessageType;
import com.sidis.flightservice.Saga.domain.SfoSagaInstance;
import com.sidis.flightservice.Saga.infrastructure.SfoSagaMetrics;
import com.sidis.flightservice.Saga.infrastructure.messaging.SagaCommandPublisher;
import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static com.sidis.flightservice.Saga.domain.SagaMessageType.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.when;

@DataJpaTest(showSql = false, properties = {"spring.config.name=sfo-test", "spring.jpa.hibernate.ddl-auto=create-drop"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({SfoSagaOrchestrator.class, SfoSagaMetrics.class})
class SfoSagaMetricsTest {
    @TestConfiguration
    static class MetricsConfig {
        @Bean
        PrometheusMeterRegistry registry() {
            return new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        }
    }

    @Autowired SfoSagaOrchestrator orchestrator;
    @Autowired PrometheusMeterRegistry registry;
    @Autowired TransactionTemplate transactions;
    @MockitoBean RouteRestClientService routes;
    @MockitoBean AircraftSearchService aircraft;
    @MockitoBean SagaCommandPublisher commands;

    @BeforeEach
    void setUp() {
        when(routes.findByRouteId(10L)).thenReturn(new RouteResponse(10L, "OPO-LIS", "ACTIVE", "DOMESTIC",
                "OPO", "LIS", 1.0, 300.0, null, null));
        when(aircraft.spotAircraftInHangar("CS-TQA")).thenReturn(Optional.of(
                new AircraftClientDTO("CS-TQA", "A320", "AVAILABLE", null, 0.0, 0.0, List.of(), null)));
    }

    @Test
    void committedStartAndSuccessCountOnceAndMeasurePersistedDuration() {
        var started = registry.get("saga.started").counter();
        var completed = registry.get("saga.completed").counter();
        var timer = registry.get("saga.duration").tag("outcome", "completed").timer();
        double starts = started.count();
        double successes = completed.count();
        long samples = timer.count();
        double previous = timer.totalTime(TimeUnit.SECONDS);
        transactions.executeWithoutResult(tx -> {
            start();
            assertEquals(starts, started.count());
            tx.setRollbackOnly();
        });
        var saga = start();
        orchestrator.resendCurrentCommand(saga.getSagaId());
        assertEquals(starts + 1, started.count());
        orchestrator.handleReply(reply(saga, ROUTE_VALIDATED));
        orchestrator.handleReply(reply(saga, SLOT_RESERVED));
        var confirmation = reply(saga, AIRCRAFT_RESERVED);
        orchestrator.handleReply(confirmation);
        orchestrator.handleReply(confirmation);

        assertEquals(successes + 1, completed.count());
        assertEquals(samples + 1, timer.count());
        var saved = orchestrator.find(saga.getSagaId());
        var elapsed = Duration.between(saved.getCreatedAt(), saved.getUpdatedAt());
        assertEquals(elapsed.toNanos() / 1e9, timer.totalTime(TimeUnit.SECONDS) - previous, 0.00001);
    }

    @Test
    void curfewIsCountedOnlyAfterCommitEvenWithRollbackAndRedelivery() {
        var curfew = registry.get("saga.compensated").tag("reason", "CURFEW").counter();
        var timer = registry.get("saga.duration").tag("outcome", "compensated").timer();
        double before = curfew.count();
        long samples = timer.count();
        var saga = start();
        orchestrator.handleReply(reply(saga, ROUTE_VALIDATED));
        var rejection = reject(saga, SLOT_REJECTED, "CURFEW");
        transactions.executeWithoutResult(tx -> {
            orchestrator.handleReply(rejection);
            assertEquals(before, curfew.count());
            tx.setRollbackOnly();
        });
        assertEquals(samples, timer.count());
        orchestrator.handleReply(rejection);
        orchestrator.handleReply(rejection);
        assertEquals(before + 1, curfew.count());
        assertEquals(samples + 1, timer.count());
    }

    @Test
    void aircraftRejectionKeepsTheOriginalReasonUntilTheSlotIsReleased() {
        var counter = registry.get("saga.compensated").tag("reason", "TURNAROUND").counter();
        double before = counter.count();
        var saga = start();
        orchestrator.handleReply(reply(saga, ROUTE_VALIDATED));
        orchestrator.handleReply(reply(saga, SLOT_RESERVED));
        orchestrator.handleReply(reject(saga, AIRCRAFT_REJECTED, "TURNAROUND"));
        assertEquals(before, counter.count());
        orchestrator.handleReply(reply(saga, SLOT_RELEASED));
        assertEquals(before + 1, counter.count());
    }

    @Test
    void timeoutsAndUnknownReasonsUseBoundedPrometheusLabels() {
        var timeout = registry.get("saga.compensated").tag("reason", "TIMEOUT_ROUTE_VALIDATION").counter();
        var other = registry.get("saga.compensated").tag("reason", "OTHER").counter();
        double timeouts = timeout.count();
        double unknown = other.count();
        orchestrator.giveUp(start().getSagaId());
        orchestrator.handleReply(reject(start(), ROUTE_REJECTED, "arbitrary payload"));
        assertEquals(timeouts + 1, timeout.count());
        assertEquals(unknown + 1, other.count());
        assertThat(registry.scrape()).contains("saga_started_total ", "saga_completed_total ",
                "saga_compensated_total{reason=\"CURFEW\"}", "saga_duration_seconds_count{outcome=\"completed\"}",
                "saga_duration_seconds_sum{outcome=\"compensated\"}").doesNotContain("arbitrary payload");
    }

    private SfoSagaInstance start() {
        var departure = LocalDateTime.of(2027, 1, 2, 10, 0);
        return orchestrator.start(10L, "CS-TQA", departure, departure.plusHours(1), "planner");
    }

    private static SagaMessage reply(SfoSagaInstance saga, SagaMessageType type) {
        return SagaMessage.of(saga.getSagaId(), saga.getFlightId(), type, "participant", Map.of());
    }

    private static SagaMessage reject(SfoSagaInstance saga, SagaMessageType type, String reason) {
        return SagaMessage.of(saga.getSagaId(), saga.getFlightId(), type, "participant", Map.of("reason", reason));
    }
}

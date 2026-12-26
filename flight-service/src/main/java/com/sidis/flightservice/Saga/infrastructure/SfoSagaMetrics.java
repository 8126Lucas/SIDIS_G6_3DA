package com.sidis.flightservice.Saga.infrastructure;

import com.sidis.flightservice.Saga.application.SfoSagaEvent;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Component
public class SfoSagaMetrics {
    private final Counter started;
    private final Counter completed;
    private final Map<String, Counter> compensated = new HashMap<>();
    private final Timer completedDuration;
    private final Timer compensatedDuration;

    public SfoSagaMetrics(MeterRegistry registry) {
        started = registry.counter("saga.started");
        completed = registry.counter("saga.completed");
        completedDuration = registry.timer("saga.duration", "outcome", "completed");
        compensatedDuration = registry.timer("saga.duration", "outcome", "compensated");

        // Expose zeroes on the first scrape and keep free-form reply data out of labels.
        for (String reason : List.of("ROUTE_NOT_ACTIVE", "AIRPORT_NOT_OPERATIONAL", "CURFEW",
                "AIRPORT_NOT_CERTIFIED", "SLOT_TAKEN", "SLOT_ALREADY_RELEASED", "AIRCRAFT_UNAVAILABLE",
                "TURNAROUND", "TIMEOUT_ROUTE_VALIDATION", "TIMEOUT_SLOT_RESERVATION",
                "ROUTE_REJECTED", "SLOT_REJECTED", "AIRCRAFT_REJECTED", "OTHER")) {
            compensated.put(reason, registry.counter("saga.compensated", "reason", reason));
        }
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void record(SfoSagaEvent event) {
        switch (event.state()) {
            case AWAITING_ROUTE_VALIDATION -> started.increment();
            case COMPLETED -> {
                completed.increment();
                completedDuration.record(event.duration());
            }
            case REJECTED -> {
                compensated.getOrDefault(event.reason(), compensated.get("OTHER")).increment();
                compensatedDuration.record(event.duration());
            }
        }
    }
}

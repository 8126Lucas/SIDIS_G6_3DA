package com.sidis.flightservice.Saga.application;

import com.sidis.flightservice.Saga.domain.SagaState;
import com.sidis.flightservice.Saga.domain.SfoSagaInstance;

import java.time.Duration;

/** Snapshot at T1 or a terminal transition, even when a different replica finishes the Saga. */
public record SfoSagaEvent(SagaState state, Duration duration, String reason) {
    static SfoSagaEvent from(SfoSagaInstance saga) {
        Duration elapsed = Duration.between(saga.getCreatedAt(), saga.getUpdatedAt());
        return new SfoSagaEvent(saga.getState(), elapsed.isNegative() ? Duration.ZERO : elapsed,
                saga.getFailureReason());
    }
}

package com.sidis.flightservice.Saga;

import com.sidis.flightservice.Saga.domain.SagaMessageType;
import com.sidis.flightservice.Saga.domain.SagaState;
import com.sidis.flightservice.Saga.domain.SfoSagaInstance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;

class SfoSagaInstanceTest {

    private SfoSagaInstance saga;

    @BeforeEach
    void setUp() {
        saga = SfoSagaInstance.start(1L, 10L, "OPO", "LIS", "CS-TQA", "A320",
                LocalDateTime.of(2026, 12, 20, 10, 0), LocalDateTime.of(2026, 12, 20, 11, 0), "planner");
    }

    @Test
    void startsWaitingForRouteValidation() {
        assertEquals(SagaState.AWAITING_ROUTE_VALIDATION, saga.getState());
        assertNotNull(saga.getSagaId());
    }

    @Test
    void successPathReachesCompleted() {
        saga.routeValidated();
        saga.slotReserved();
        saga.complete();
        assertEquals(SagaState.COMPLETED, saga.getState());
        assertTrue(saga.getState().isTerminal());
    }

    @Test
    void aircraftRejectionGoesThroughSlotCompensation() {
        saga.routeValidated();
        saga.slotReserved();
        saga.startSlotCompensation("TURNAROUND");
        assertEquals(SagaState.COMPENSATING_SLOT, saga.getState());
        saga.reject("ignored, first reason is kept");
        assertEquals(SagaState.REJECTED, saga.getState());
        assertEquals("TURNAROUND", saga.getFailureReason());
    }

    @Test
    void onlyExpectedRepliesAreAccepted() {
        assertTrue(saga.expects(SagaMessageType.ROUTE_VALIDATED));
        assertFalse(saga.expects(SagaMessageType.SLOT_RESERVED));
        assertFalse(saga.expects(SagaMessageType.AIRCRAFT_RESERVED));
    }

    @Test
    void duplicatedReplyIsNotExpectedAfterTransition() {
        saga.routeValidated();
        assertFalse(saga.expects(SagaMessageType.ROUTE_VALIDATED));
    }

    @Test
    void terminalSagaExpectsNothing() {
        saga.reject("CURFEW");
        for (SagaMessageType type : SagaMessageType.values()) {
            assertFalse(saga.expects(type));
        }
    }

    @Test
    void invalidTransitionIsRefused() {
        assertThrows(IllegalStateException.class, () -> saga.complete());
        saga.reject("CURFEW");
        assertThrows(IllegalStateException.class, () -> saga.reject("again"));
    }

    @Test
    void commandSentCountsAttemptsAndTransitionResetsThem() {
        saga.commandSent();
        saga.commandSent();
        assertEquals(2, saga.getAttempts());
        saga.routeValidated();
        assertEquals(0, saga.getAttempts());
    }
}

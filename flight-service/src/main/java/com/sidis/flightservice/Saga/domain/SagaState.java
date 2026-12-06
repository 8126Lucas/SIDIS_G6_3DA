package com.sidis.flightservice.Saga.domain;

import java.util.EnumSet;
import java.util.Set;

/**
 * States of one "Schedule Flight Operation" (SFO) Saga instance.
 *
 * <pre>
 * T1 ─► AWAITING_ROUTE_VALIDATION ─RouteValidated─► AWAITING_SLOT ─SlotReserved─► AWAITING_AIRCRAFT ─AircraftReserved─► COMPLETED (T4)
 *              │ RouteRejected                         │ SlotRejected                    │ AircraftRejected
 *              └───────────────────────────────────────┴─────────────────────────────────┴──► COMPENSATION_REQUIRED
 * </pre>
 *
 * {@code COMPENSATION_REQUIRED} records that a step failed and the Saga must be compensated; the
 * compensating transactions themselves (release slot, reject flight) are implemented in issue #53.
 */
public enum SagaState {
    AWAITING_ROUTE_VALIDATION,
    AWAITING_SLOT,
    AWAITING_AIRCRAFT,
    COMPENSATION_REQUIRED,
    COMPLETED;

    /** States in which the orchestrator is still waiting for a reply. */
    public static final Set<SagaState> ACTIVE =
            EnumSet.of(AWAITING_ROUTE_VALIDATION, AWAITING_SLOT, AWAITING_AIRCRAFT);

    /** No more commands are sent by this orchestrator in these states. */
    public boolean isTerminal() {
        return this == COMPLETED || this == COMPENSATION_REQUIRED;
    }
}

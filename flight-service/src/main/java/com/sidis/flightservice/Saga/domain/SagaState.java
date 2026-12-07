package com.sidis.flightservice.Saga.domain;

import java.util.EnumSet;
import java.util.Set;

/**
 * States of one "Schedule Flight Operation" (SFO) Saga instance.
 *
 * <pre>
 * T1 ─► AWAITING_ROUTE_VALIDATION ─RouteValidated─► AWAITING_SLOT ─SlotReserved─► AWAITING_AIRCRAFT ─AircraftReserved─► COMPLETED (T4)
 *              │ RouteRejected                         │ SlotRejected                    │ AircraftRejected
 *              ▼                                       ▼                                 ▼
 *          REJECTED  ◄──────────────────────────── REJECTED  ◄──SlotReleased──  COMPENSATING_SLOT
 * </pre>
 */
public enum SagaState {
    AWAITING_ROUTE_VALIDATION,
    AWAITING_SLOT,
    AWAITING_AIRCRAFT,
    COMPENSATING_SLOT,
    COMPLETED,
    REJECTED;

    /** States in which the orchestrator is still waiting for a reply. */
    public static final Set<SagaState> ACTIVE =
            EnumSet.of(AWAITING_ROUTE_VALIDATION, AWAITING_SLOT, AWAITING_AIRCRAFT, COMPENSATING_SLOT);

    public boolean isTerminal() {
        return this == COMPLETED || this == REJECTED;
    }
}

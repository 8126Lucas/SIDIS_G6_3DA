# WP1 · Scheduling flights and handling unscheduled maintenance

## Why the two workflows use different Saga patterns

Scheduling a flight has one outcome for one flight. The order of the checks matters because a
rejected aircraft reservation requires the departure slot to be released. In the
[SFO Saga](architecture/decisions/ADR-007-sfo-orchestrated-saga.md), `flight-service` persists the
current step and decides which command to send next.

An unscheduled maintenance incident can affect zero, one or several flights. The aircraft must
stay grounded while the maintenance team investigates, even if flight operations cannot find a
substitute. The [GAUM design](architecture/decisions/ADR-011-gaum-choreographed-saga.md) therefore
lets the services react separately to the same grounding event.

## GAUM event flow

Each dashed arrow represents an event delivered through RabbitMQ. The arrows identify the publisher
and subscriber. The local transactions are numbered as in ADR-011.

```mermaid
sequenceDiagram
    participant M as maintenance-service
    participant A as aircraft-service
    participant F as flight-service
    participant P as airport-service
    Note over M: G1 · Open maintenance record
    M-->>A: UnscheduledMaintenanceReported
    alt Registration cannot be verified
        A-->>M: GroundingRejected
        Note over M: Flag the report for correction
    else Aircraft grounded
        Note over A: G2 · Block new bookings
        par Maintenance
            A-->>M: AircraftGrounded
            Note over M: G3 · Start work
        and Flight recovery
            A-->>F: AircraftGrounded
            Note over F: G4 · Find affected future flights
            loop Each affected flight
                F-->>A: FlightDisrupted
                Note over A: G5 · Check replacement availability
                alt Replacement reserved
                    A-->>F: SubstituteReserved
                    alt Flight version still matches
                        Note over F: G6 · Change assignment
                        F-->>A: FlightReassigned
                    else Flight changed concurrently
                        F-->>A: ReassignmentRejected
                        Note over A: Release only this replacement
                        A-->>F: SubstituteReleased
                    end
                else No eligible aircraft
                    A-->>F: NoSubstituteAvailable
                    Note over F: G6 · Cancel flight
                    F-->>A: FlightCanceled
                    F-->>P: FlightCanceled
                    Note over P: G7 · Release original SFO slot
                    P-->>F: DepartureSlotReleased
                end
            end
        end
        M-->>A: MaintenanceCompleted with clearance
        Note over A: Check remaining groundings before activation
    end
```

With no affected flights, G4 emits `NoFlightsAffected` and the loop has zero iterations. Maintenance
clearance is independent of the duration of the recovery loop.

## Comparison

| Aspect | SFO · orchestration | GAUM · proposed choreography |
|---|---|---|
| Control | The flight orchestrator issues commands and accepts replies for the current step. | Each participant reacts to an event and publishes its own result. |
| Progress | One versioned `sfo_saga` row per scheduling request. | A maintenance record, aircraft history and an attempt per affected flight. |
| Failure | Before the pivot a rejected booking can lead to slot release and flight rejection. | A failed reassignment releases the substitute. Grounding remains in force. |
| Duplicate delivery | The participant replays the saved decision for the Saga and operation. | Each participant checks event IDs and the current reassignment attempt. |
| Recovery | The retrier resends the pending command. The client polls one Saga. | Local outboxes retry publication. Operators follow the incident and individual flight IDs. |
| Main trade-off | Easy to inspect the sequence. A new step changes the orchestrator. | Independent reactions and parallel work. The complete sequence must be reconstructed from events. |

For example, if an aircraft is grounded before two departures, the first flight can retain its slot
and depart with a substitute. The second may be canceled and return its slot. Both outcomes belong
to the same maintenance incident and neither authorizes the grounded aircraft to fly.

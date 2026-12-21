# ADR-012 · Choreography for unscheduled maintenance (GAUM)

**Date:** December 21, 2026

**Status:** Proposed design. No runtime changes.

**Author:** Gustavo Abrantes (1231121)

**Domain:** Unscheduled aircraft maintenance (GAUM), WP1, issue #66

## Context

An unscheduled maintenance report can affect several future flights. An aircraft may remain
unavailable even if no replacement can be found. The maintenance record, aircraft availability,
flight assignments and departure slots belong to separate services.

## Decision

Use RabbitMQ events on a proposed topic exchange `gaum.events`. Each service subscribes to facts
it can act on, commits a local transaction and publishes the outcome. The publisher does not
choose the next participant. The [sequence diagram and comparison with SFO](../../wp1-sagas.md)
show the recovery paths.

| Step | Owner and input | Local transaction | Event |
|---|---|---|---|
| G1 | maintenance-service receives a defect report | Open an `INLINE` maintenance record with the registration and affected interval. | `UnscheduledMaintenanceReported` |
| G2 | aircraft-service receives the report | Check the registration and append `AircraftSentToMaintenance` to the aircraft stream. Block new reservations for the affected aircraft. | `AircraftGrounded` or `GroundingRejected` |
| G3 | maintenance-service receives `AircraftGrounded` | Mark the work as `ONGOING`. | `MaintenanceStarted` |
| G4 | flight-service receives `AircraftGrounded` independently | Identify affected future flights and record one reassignment attempt per flight. If none are affected, record the empty result. | `FlightDisrupted` per affected flight or `NoFlightsAffected` |
| G5 | aircraft-service receives `FlightDisrupted` | Reserve an eligible substitute for the flight window, respecting turnaround and availability. | `SubstituteReserved` or `NoSubstituteAvailable` |
| G6 | flight-service receives the result | Check the flight version. Apply the substitute if still applicable. If there is no replacement, cancel the affected future flight and retain its audit history. | `FlightReassigned`, `ReassignmentRejected` or `FlightCanceled` |
| G7 | airport-service receives `FlightCanceled` | Release the original departure slot using the original SFO reservation ID. An unchanged departure keeps its slot. | `DepartureSlotReleased` |

Grounding is the safety decision. It survives failures in flight recovery. A later maintenance
completion and explicit clearance allow aircraft-service to restore availability after checking
that no other grounding remains active. Completing a repair never reinstates canceled flights.

## Compensation and recovery

- **G2 rejects the report.** Maintenance flags the record for correction, retaining the defect and
  reason. There is no reassignment until the registration has been verified.
- **G6 rejects a reserved substitute.** Aircraft-service consumes `ReassignmentRejected` and releases
  only the provisional booking identified by `replacementId`. It publishes `SubstituteReleased`.
  Flight-service rechecks the current flight before starting a new attempt.
- **No substitute.** Cancellation triggers G7 and allows aircraft-service to close the original
  booking. `FlightReassigned` also closes that original booking. Neither outcome clears the grounding.
- **Transient delivery failure.** Each service stores its events in a local outbox with the business
  change. A relay retries publication. Consumers record the event ID in the transaction that applies
  the change. A missing reply alone is insufficient evidence for canceling a flight.

## Identity and ordering

Use `maintenanceId` for the whole incident, `eventId` for delivery, `causationId` for the preceding
event and `(maintenanceId, flightId, attempt)` for a reassignment. Carry the registration, the affected
interval, the original SFO ID and, when applicable, the replacement ID. Each event also carries its
schema version, occurrence time and principal. A late outcome from a previous attempt cannot overwrite
a newer assignment. A release must match its reservation ID.

## Consequences

Maintenance and flight recovery can proceed independently after grounding. There is no central row
tracking the incident. Diagnostics must correlate events by maintenance ID and flight ID and detect
unresolved reservations. Adding a subscriber is straightforward, but changing event semantics requires
coordination between all subscribers. A central orchestrator would make the recovery order more
explicit at the cost of coupling it to every branch of the incident.

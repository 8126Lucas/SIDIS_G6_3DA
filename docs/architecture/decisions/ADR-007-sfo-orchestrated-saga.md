# ADR: SFO Saga orchestrated by flight-service, with T2 split into T2a/T2b

**Date:** December 6, 2026

**Status:** Proposed

**Author:** Gustavo Abrantes (1231121)

**Domain:** flight-service, route-service, airport-service, aircraft-service (WP1 a, issues #51 and #53)

## Context
Scheduling a flight operation changes data owned by several services (flight, route, airport, aircraft),
each with its own database, so it can no longer be one ACID transaction. Assignment 3 (WP1 a) requires an
orchestrated Saga in Flight Operations, with commands and replies exchanged through the message broker and
the Saga state persisted so that a restarted replica can resume or compensate it.

The statement describes a single "Airports & Routes" service, but in our architecture routes and airports
are two services (`route-service` and `airport-service`).

## Decision
1. **Orchestration** in `flight-service` (`SfoSagaOrchestrator`), with the following steps:

   | Step | Service | Action | Type | Compensation |
   |---|---|---|---|---|
   | T1 | flight | create flight `PENDING` | compensable | flight → `REJECTED` |
   | T2a | route | route is active | read-only | none |
   | T2b | airport | certification, R0 curfew, reserve departure slot | compensable | `RELEASE_SLOT` |
   | T3 | aircraft | reserve aircraft, 36 min turnaround, no maintenance due | **pivot** | none |
   | T4 | flight | flight → `SCHEDULED` | retriable | none |

   T3 is the pivot because it is the most contended resource (two Sagas competing for the same aircraft);
   every compensable step comes before it, so a failure in T3 compensates T2b and T1, as in the statement's
   worked example.

2. **T2 is split into T2a and T2b**, which the statement allows ("at least the following local transactions").
   Each service validates only the data it owns, and no synchronous call between route-service and
   airport-service is needed inside the Saga.

3. **Messaging:** a direct exchange `sfo.commands`, with one quorum queue per participant, and a topic exchange
   `sfo.replies`, whose single quorum queue is shared by all flight-service replicas. All messages use one
   envelope (`SagaMessage`), with `messageId`, `sagaId` (correlation id and participant reservation key),
   `principal` and `schemaVersion`.

4. **State:** table `sfo_saga` in the flight database, shared by the flight-service replicas, with
   `@Version` optimistic locking. A command is sent only after the commit. A scheduled job resends the
   pending command of Sagas without a reply after 30 s, and gives up after 5 attempts. Giving up only happens
   before the pivot; during T3 and during compensations the job keeps retrying.

5. **Compensations (#53)** run in reverse order of the completed steps:
   - `ROUTE_REJECTED` / `SLOT_REJECTED` (e.g. R0 curfew): nothing was reserved, only T1 is compensated
     (flight → `REJECTED`, Saga → `REJECTED`).
   - `AIRCRAFT_REJECTED` (pivot failed): Saga → `COMPENSATING_SLOT`, command `RELEASE_SLOT`; after
     `SLOT_RELEASED` the flight and the Saga become `REJECTED`.
   - No reply to `RESERVE_SLOT` after the maximum attempts: `RELEASE_SLOT` is sent anyway (the slot may
     have been reserved and the reply lost; the participant treats an unknown `sagaId` as a no-op) and the
     flight is rejected.
   - The flight is never deleted; `REJECTED` keeps the outcome auditable. The first failure reason is kept.
   - Compensations are retriable and must be idempotent by `sagaId` in the participants.

6. **API:** `POST /api/v3/flights` answers `202 Accepted` with `Location: /api/v3/flights/sagas/{sagaId}`.

## Alternatives considered
- **Choreography:** rejected for SFO. There are 4 or 5 steps with an explicit pivot and compensations, and the
  flow would be implicit and hard to trace (GAUM uses choreography; see its ADR).
- **Synchronous REST orchestration:** rejected. The statement requires the broker, and a slow participant
  would block HTTP threads.
- **Single T2 in airport-service calling route-service by REST:** rejected because it adds a synchronous
  dependency inside a Saga step.
- **Transactional outbox:** postponed. Sending after commit plus the retrier covers lost commands, because
  the Saga state always says which command is pending. The outbox is a future improvement.
- **Workflow engine (Temporal, Camunda):** rejected, because it adds infrastructure that is out of scope.

## Consequences
- The client must poll the Saga status (eventual consistency, visible `PENDING` state).
- Participants must implement idempotent handlers keyed by `sagaId` (issues of T2a, T2b and T3) and declare
  their queues with the same arguments.
- Countermeasures for the lack of isolation between concurrent Sagas (WP1 c), since intermediate states
  are visible to other Sagas:
  - **Semantic lock:** the flight stays `PENDING` and the slot is held under the `sagaId` until the Saga
    ends, so other Sagas and queries can tell it is not confirmed.
  - **Version check:** optimistic concurrency (`@Version` / expected version on the aircraft event stream),
    so two Sagas competing for the same aircraft with overlapping windows can never both succeed.
  - Compensations only undo what this Saga reserved (identified by `sagaId`).
- `RELEASE_SLOT` / `SLOT_RELEASED` must be implemented by airport-service (its own issue).

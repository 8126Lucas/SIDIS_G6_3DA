# ADR: SFO Saga orchestrated by flight-service, with T2 split into T2a/T2b

**Date:** December 6, 2026

**Status:** Implemented (#51, #53, #55, #65). Status, verification and known limits updated on December 27, 2026.

**Author:** Gustavo Abrantes (1231121)

**Domain:** flight-service, route-service, airport-service, aircraft-service (WP1 a, issues #51, #53, #55 and #65)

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
   | T3 | aircraft | check current readiness, reserve aircraft with 36 min turnaround | **pivot** | none |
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
   before the pivot; during T3 and during compensations the job keeps retrying. The job runs in every replica
   (see [Known limits](#known-limits)).

5. **Compensations (#53)** run in reverse order of the completed steps:
   - `ROUTE_REJECTED` / `SLOT_REJECTED` (e.g. R0 curfew): nothing was reserved, only T1 is compensated
     (flight → `REJECTED`, Saga → `REJECTED`).
   - `AIRCRAFT_REJECTED` (pivot failed): Saga → `COMPENSATING_SLOT`, command `RELEASE_SLOT`; after
     `SLOT_RELEASED` the flight and the Saga become `REJECTED`.
   - No reply to `RESERVE_SLOT` after the maximum attempts: `RELEASE_SLOT` is sent anyway (the slot may
     have been reserved and the reply lost; the participant treats an unknown `sagaId` as a no-op) and the
     flight is rejected. This `RELEASE_SLOT` is sent only once (see [Known limits](#known-limits)).
   - The flight is never deleted; `REJECTED` keeps the outcome auditable. The first failure reason is kept.
   - Compensations are retriable and must be idempotent by `sagaId` in the participants.

6. **API:** `POST /api/v3/flights` answers `202 Accepted` with `Location: /api/v3/flights/sagas/{sagaId}`.

## Idempotent consumers (#55)

Each participant declares its own quorum queue and reads the v1 JSON envelope into a local
`SagaMessage` record. The broker contract consists of the routing keys and JSON fields.

| Consumer | Operation | Durable state |
|---|---|---|
| route-service | `VALIDATE_ROUTE` | `sfo_route_receipts` stores the first validation result |
| airport-service | `RESERVE_SLOT`, `RELEASE_SLOT` | `sfo_airport_receipts` retains both decisions. `sfo_departure_slots` holds active slots |
| aircraft-service | `RESERVE_AIRCRAFT` | `sfo_aircraft_receipts` retains the decision. `sfo_aircraft_bookings` holds bookings |
| flight-service | Replies for the current step | `sfo_processed_replies` stores accepted message IDs per Saga |

RabbitMQ can redeliver the same message. The orchestrator can also retry a step with a new
`messageId`. Each command type occurs once per Saga, so participants key the decision by
(`sagaId`, command type). A receipt contains the original flight ID, first command ID and full
reply. Each service inserts its local receipt with `ON CONFLICT DO NOTHING` and locks that row
for update. This serializes concurrent deliveries, including a release racing with a reservation.

The receipt and local change commit together. The consumer publishes its reply after commit.
On failure before commit, both changes roll back. After commit, a retry replays the original
reply, including its message ID and any rejection reason. Receipts must outlive possible retries.

In aircraft-service, Spring invokes `AfterCommitRabbitMqPublisher` during transaction completion.
If the send fails, Spring logs the exception without propagating it to the listener. The booking
is already committed. The orchestrator retries the pending command with the same `sagaId`,
so the aircraft participant can send the stored reply again.

Each participant logs the command and decision with `sagaId` in the MDC. Malformed commands
are rejected without requeue before a receipt is written. RabbitMQ sends those messages to
the [command queue's DLQ](ADR-014-rabbitmq-dead-letters.md). A valid business rejection still produces a durable reply.

A release only removes the slot owned by its Saga. When release arrives first, its receipt prevents
a late reservation. When the original reservation succeeded, redelivery after release replays
the original decision without re-creating the slot.

The orchestrator checks the flight ID, schema version, expected reply type and message ID in the
same transaction as the Saga transition. A stale reply with a new ID cannot repeat a completed
step. A duplicate confirmation or compensation cannot publish a second flight update.

## Departure curfew (#65, R0)

In T2b the departure airport defines its curfew as the time outside its own `operationalHours`.
The SFO request supplies `scheduledDeparture` as a local date and time at the origin, without a UTC
offset. The check uses that local time directly, independently of the server's time zone.

Opening is inclusive and closing is exclusive. For example, `06:00-23:00` blocks departures
from 23:00 until 06:00 the following day. The default `07:00-22:00` blocks 22:00 through 06:59.
An overnight opening interval can cross midnight and `24h` disables the curfew. Missing or
unparseable hours prevent a booking. The existing airport details endpoint configures the hours,
so changing the schedule requires no separate curfew settings.

Outside the permitted window the participant records `SLOT_REJECTED` with reason `CURFEW`.
The orchestrator rejects the pending flight, retains the reason and skips aircraft reservation.
There is no slot to release. Duplicate commands replay the rejection.

## Verification

Run `./mvnw -pl flight-service,route-service,airport-service,aircraft-service "-Dtest=Sfo*Test" test`.
The tests cover duplicate delivery, concurrent decisions, rollback, lost replies, compensation,
time boundaries and repeated flight updates. Configure a test PostgreSQL database for aircraft-service.
Its persistence tests exercise the native insert, the first event lock and the 36-minute turnaround.
The other persistence tests use H2.

Most of these tests simulate the broker. `SfoBrokerIntegrationTest` uses a real RabbitMQ and is skipped unless
`SIDIS_TEST_RABBIT_PORT` is set. The [validation page](../../sfo-resilience-validation.md) has the results and a script
that starts the PostgreSQL and RabbitMQ containers.

The [failure experiments](../../failure-experiments.md) ran the Saga on the Kubernetes deployment and stopped a
participant or RabbitMQ with Sagas in progress. All Sagas reached a final state. After a RabbitMQ restart or kill,
all of them completed. A 100 s outage led to rejected flights and showed the first two limits below.

Before a live broker test, check the existing SFO queue types. Declaring a classic queue as
quorum under the same name can fail with `PRECONDITION_FAILED`. Use an isolated virtual host
or coordinate a migration with the broker operator to preserve pending messages.

## Known limits

None of them is fixed yet. The first two were measured in the [failure experiments](../../failure-experiments.md#6-problems-found).

- **A slot can stay booked for a rejected flight.** If the broker is down when the Saga gives up in T2b, the only
  `RELEASE_SLOT` is lost. The Saga is already `REJECTED`, so the job does not send it again. Moving to
  `COMPENSATING_SLOT` would fix it, because that state is retried until the reply arrives.
- **The 5 attempts can run out early.** Several replicas can resend the command of the same Saga in one round, and each
  one counts as an attempt. Letting one replica handle each Saga would fix it (for example `FOR UPDATE SKIP LOCKED`).
- **`sfo_saga` stores at most 10 characters of the aircraft registration.** aircraft-service accepts longer ones, and
  scheduling a flight with one of them answers `500`.

## Alternatives considered
- **Choreography:** rejected for SFO. There are 4 or 5 steps with an explicit pivot and compensations, and the
  flow would be implicit and hard to trace (see the [GAUM design](ADR-012-gaum-choreographed-saga.md)).
- **Synchronous REST orchestration:** rejected. The statement requires the broker, and a slow participant
  would block HTTP threads.
- **Single T2 in airport-service calling route-service by REST:** rejected because it adds a synchronous
  dependency inside a Saga step.
- **Transactional outbox:** postponed. Sending after commit plus the retrier covers lost commands, because
  the Saga state always says which command is pending. The exception is the `RELEASE_SLOT` sent when the Saga gives
  up (see [Known limits](#known-limits)). The outbox is a future improvement.
- **Workflow engine (Temporal, Camunda):** rejected, because it adds infrastructure that is out of scope.

## Consequences
- The client must poll the Saga status (eventual consistency, visible `PENDING` state).
- The participants and the orchestrator must keep their queue arguments and envelope fields compatible.
- Countermeasures for the lack of isolation between concurrent Sagas (WP1 c), since intermediate states
  are visible to other Sagas:
  - **Semantic lock:** the flight stays `PENDING` and the slot is held under the `sagaId` until the Saga
    ends, so other Sagas and queries can tell it is not confirmed.
  - **Concurrency control:** the Saga uses `@Version`. Competing reservations lock the origin airport
    or the aircraft's first event before checking availability. Aircraft readiness uses the current
    event stream. Future maintenance windows are not queried.
  - Compensations only undo what this Saga reserved (identified by `sagaId`).

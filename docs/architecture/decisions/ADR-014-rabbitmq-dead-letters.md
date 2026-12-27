# ADR-014 · RabbitMQ dead-letter queues

**Date:** December 21, 2026

**Status:** Implemented

**Author:** Gustavo Abrantes (1231121)

**Scope:** WP3, [issue #70](https://github.com/8126Lucas/SIDIS_G6_3DA/issues/70)

## Context

An event that repeatedly fails to update Redis can monopolise a consumer. Previously, a
malformed SFO command rejected without requeue could be lost. Operators need the message
and its origin to diagnose the failure.

## Decision

Spring AMQP allows two listener attempts per delivery. After a temporary failure it waits
800–1200 ms before the one retry, using the [group 6 retry settings](ADR-015-retry-backoff-jitter.md).
The same configuration applies to the standard listener factory and the SFO reply factory.

* On success the container acknowledges the delivery. A business rejection such as
  `SLOT_REJECTED` is part of the Saga and follows the normal reply path.
* A conversion failure or an explicit `AmqpRejectAndDontRequeueException` skips retries.
  The retry policy inspects the cause inside the listener exception.
* After the last failure, Spring's reject-and-don't-requeue recoverer causes RabbitMQ to
  dead-letter the original message. Each source queue uses `sidis.dlx`, a durable direct
  exchange, with its own name as the dead-letter routing key.

Each source has a durable quorum queue named `<source>.dlq`. No listener, TTL or dead-letter
route on those queues sends messages back automatically. Separate destinations allow operators
to inspect a failed projection without consuming a Saga command.

| Purpose | Source queues |
| --- | --- |
| Aircraft and model projections | `aircraft.sync.queue`, `aircraftmodel.sync.queue` |
| Airport, route and flight projections | `airport.sync.queue`, `route.sync.queue`, `flight.sync.queue` |
| Maintenance projections | `maintenance.sync.queue`, `maintenancetemplate.sync.queue` |
| SFO commands | `route-service.sfo.commands`, `airport-service.sfo.commands`, `aircraft-service.sfo.commands` |
| SFO replies | `flight-service.sfo.replies` |

Flight and each participant declare identical arguments for the shared command queues.
Existing single-active-consumer settings on projections and the quorum type of SFO queues
are preserved. The attempt limit applies to a single delivery. Broker disconnects, a new
command sent by the Saga retrier and startup republication can produce new deliveries.

## Deployment and diagnosis

A fresh virtual host gets the topology at application startup. Queue arguments live in the
services so the topology is reproducible without management API access. A broker policy would
allow live changes but would need separate provisioning in every environment.

**Existing brokers need a coordinated rollout.** Redeclaring a queue with different
`x-dead-letter-exchange` or `x-dead-letter-routing-key` arguments can fail with
`PRECONDITION_FAILED`. Check the existing arguments, stop publishers and let pending work
drain before replacing empty queues, or migrate to a fresh virtual host with the required
permissions. Preserve pending messages. Upgrade all services declaring a shared queue together.

In RabbitMQ Management, open **Queues and Streams**, select the source's `.dlq`, then use
**Get messages** with requeue enabled to inspect without consuming the entry. Check the
original body, `sagaId` or message ID where present, and the `x-death` queue, exchange,
routing keys and reason. One rejected delivery gives one death even after two local attempts.
Fix the cause and check the current Saga or projection version before considering a manual
replay. A dead letter does not trigger a compensation or repair Redis by itself.

## Verification

Run the configuration tests from the project root.

```sh
./mvnw -pl aircraft-service,airport-service,flight-service,maintenance-service,route-service test -Dtest=RabbitMQConfigTest
```

The integration tests use a real, dedicated RabbitMQ with production queue names. Use an
empty disposable broker only. The suite runs when `SIDIS_TEST_RABBIT_PORT` is set. It loads
the two flight listener factories and simulates failures at the Redis and Saga boundaries.
It also rejects commands directly on the broker to verify each participant's DLQ binding.

```powershell
$broker = docker run --rm -d -p 127.0.0.1::5672 rabbitmq:3.12-management-alpine
if ($LASTEXITCODE -ne 0) { throw "RabbitMQ failed to start" }
try {
    docker exec $broker rabbitmqctl await_startup
    if ($LASTEXITCODE -ne 0) { throw "RabbitMQ is unavailable" }
    $env:SIDIS_TEST_RABBIT_PORT = (docker port $broker 5672/tcp).Split(':')[-1]
    .\mvnw.cmd -pl flight-service test '-Dtest=DeadLetterIntegrationTest'
} finally {
    Remove-Item Env:SIDIS_TEST_RABBIT_PORT -ErrorAction SilentlyContinue
    docker stop $broker
}
```

# ADR-016 · Timeouts, bulkheads and fallback

**Date:** December 24, 2026

**Status:** Implemented

**Author:** Gustavo Abrantes (1231121)

**Scope:** WP3, [issue #69](https://github.com/8126Lucas/SIDIS_G6_3DA/issues/69)

## Context

Flight scheduling needs current route and aircraft details. An unavailable route service must
neither exhaust the caller's capacity for aircraft lookups nor allow a flight to be scheduled
with missing data. A failed search must remain distinguishable from a successful empty search.

## Decision

The five domain services use the [group 6 timeout of 900 ms](https://github.com/8126Lucas/SIDIS_G6_3DA/issues/49)
from `aisafe.resilience.timeout`. Each REST attempt has separate connect and read timeouts.
The Apache client in flight-service also limits the wait for a pooled connection. Each
blocking gRPC attempt gets a fresh deadline. A REST read timeout bounds inactivity while
reading. Connection setup, successive reads and [retry backoff](ADR-015-retry-backoff-jitter.md)
can make the total operation take longer than 900 ms.

Each replica has a Resilience4j semaphore bulkhead for each [destination and protocol](ADR-013-circuit-breakers.md).
The bulkheads use the existing names `routeRest`, `routeGrpc`, `flightRest`, `aircraftRest`,
`aircraftGrpc` and `airportRest`. Each service configures only the clients it calls.
The two gRPC adapter methods that delegate to REST take only the REST permit.

We chose an initial limit of 10 concurrent attempts per bulkhead and zero queue time.
This keeps a slow dependency from holding an unbounded number of concurrent requests.
The limit is a tuning choice. Adjust `resilience4j.bulkhead.configs.default.max-concurrent-calls`
or a single instance after measuring throughput and rejection rates under load.

1. The circuit breaker checks the call and records one final outcome.
2. Retry handles eligible reads. Each attempt acquires a permit and releases it on success
   or failure, before any backoff. A full bulkhead fails immediately. Retry skips this
   failure and the circuit ignores it because no downstream call took place.
3. If the operation cannot complete, the HTTP exception handler returns `503 Service Unavailable`
   with the existing `ErrorDetails` format for an open circuit, saturation, missing instances,
   connection failures, timeouts, HTTP 5xx or gRPC `UNAVAILABLE`, `DEADLINE_EXCEEDED`,
   `RESOURCE_EXHAUSTED` and `INTERNAL`. Business errors keep their existing handling.

## Consequences

The fallback refuses operations that need unavailable data. The [SFO orchestrator](ADR-007-sfo-orchestrated-saga.md)
does both lookups before T1, so a failed lookup creates no flight, Saga or message.
The client sends a route PATCH once. A timeout can leave the remote outcome unknown.
The caller should check the route before attempting another update. No extra retry runs
through a second protocol. Asynchronous Saga recovery and RabbitMQ delivery keep their own policies.

## Verification

Run the focused tests from the project root with Java 21.

```sh
./mvnw -pl aircraft-service,airport-service,flight-service,maintenance-service,route-service test -Dtest='*CircuitBreakerTest,*GrpcAdapterTest,RetryPolicyTest,RestTimeoutTest,SfoSagaOrchestratorTest,MtlsRestTest'
```

The tests exercise a slow local HTTP server, pending in-process RPCs, concurrent calls,
isolation of REST and gRPC permits, recovery of capacity, HTTP error mapping, and refusal
of SFO before T1. The concurrency tests lower one instance's limit to one to force saturation.
The mTLS tests check that the REST clients still present their service certificates.

On December 24, 2026, the five modules passed all 65 selected tests with JDK 25 targeting
Java 21. The run used local test servers and simulated dependencies.

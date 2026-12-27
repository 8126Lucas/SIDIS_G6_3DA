# ADR-013 · Circuit breakers for synchronous service calls

**Date:** December 21, 2026

**Status:** Implemented

**Author:** Gustavo Abrantes (1231121)

**Scope:** WP3, [issue #67](https://github.com/8126Lucas/SIDIS_G6_3DA/issues/67)

## Context

A flight request can consult routes, aircraft and airports. If route lookup fails repeatedly,
continuing to send requests ties up caller threads. An aircraft lookup can still succeed.
The route and aircraft services also expose different operations over REST and gRPC.

## Decision

Use Resilience4j with Spring AOP at the outgoing client boundary. Each replica keeps its own
circuit per destination and protocol. A restart clears that replica's history.

| Caller | REST circuits | gRPC circuits |
| --- | --- | --- |
| `flight-service` | `routeRest`, `airportRest`, `aircraftRest` | — |
| `airport-service` | `routeRest` | — |
| `route-service` | `airportRest`, `aircraftRest` | — |
| `aircraft-service` | `routeRest`, `flightRest` | `routeGrpc` |
| `maintenance-service` | `aircraftRest` | `aircraftGrpc` |

The REST client class annotation covers all public operations, including the route lookup used
when scheduling a flight. Only RPC methods on the two gRPC adapters carry a circuit annotation.
When an adapter delegates to REST, only the REST circuit records the result.

The group 6 [failure threshold is 45%](https://github.com/8126Lucas/SIDIS_G6_3DA/issues/49).
The count window is `10 + G = 16` calls. We wait for a full window before evaluating it.
The recovery settings are local design choices in each service's `application.properties`.

| State | Behaviour |
| --- | --- |
| `CLOSED` | Open when at least 8 of the last 16 calls fail. Seven failures give 43.75% and eight give 50%. |
| `OPEN` | Refuse calls for 10 seconds. The next request starts recovery. |
| `HALF_OPEN` | Allow three probes. Two or three failures reopen the circuit. Otherwise close it and start a fresh window. |

All five services set the Spring aspect order explicitly. The circuit breaker (100) wraps
[Retry](ADR-015-retry-backoff-jitter.md) (200), which acquires a
[semaphore bulkhead](ADR-016-timeout-bulkhead-fallback.md) permit (300) for each attempt.
An open circuit blocks the first attempt. Otherwise the circuit sees only the final outcome.

If the first attempt receives HTTP 503, it releases its permit before backoff. Another
caller can take the last permit before the second attempt. In that case the circuit sees
only `BulkheadFullException`, which it ignores as a local rejection. The initial 503
therefore adds no failure to the circuit's sliding window.

## Failure handling

* Connection failures, HTTP 5xx, gRPC `UNAVAILABLE` and expired deadlines count as failures.
* Propagated HTTP 4xx and the domain exceptions used to translate them are ignored. The gRPC
  predicate also checks wrapped causes for request, authorization and lookup errors. A client
  that already returns an empty result for a missing resource completes successfully.
* A refused call throws `CallNotPermittedException` before the client contacts the dependency.
  The HTTP exception handler returns `503 Service Unavailable` with the existing `ErrorDetails`
  format. Downstream HTTP 500, 502, 503 and 504 also map to 503. Other downstream 5xx
  responses such as 501 count as circuit failures but go to the generic HTTP 500 handler.
* RabbitMQ delivery, Saga compensation and forwarding to another replica are outside these
  circuits. This change adds no fallback data or retries to writes.

## Alternatives and consequences

A single circuit per caller could block healthy dependencies. A circuit per endpoint would take
longer to collect 16 samples on rarely used operations. Grouping by destination and protocol
shares evidence across operations, so one failing endpoint can temporarily block others on
the same client. Lightly used replicas can take longer to detect an outage.

## Verification

Run the following command at the repository root with Java 21.

```sh
./mvnw -pl aircraft-service,airport-service,flight-service,maintenance-service,route-service test -Dtest='*CircuitBreakerTest'
```

The tests load each service's settings and Spring proxies with simulated dependencies. They
cover the 43.75% to 50% transition, HTTP 503, recovery in both directions, ignored errors, isolated
destinations and protocols, and accounting across retries. The airport test shortens the
open interval to 50 ms to exercise recovery on the next request.

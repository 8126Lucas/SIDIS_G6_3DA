# ADR-013 · Circuit breakers for synchronous service calls

**Date** December 21, 2026

**Status** Implemented

**Scope** WP3, [issue #67](https://github.com/8126Lucas/SIDIS_G6_3DA/issues/67)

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
We chose a count window of 20 so the threshold corresponds to exactly 9 failures.
The recovery settings are local design choices in each service's `application.properties`.

| State | Behaviour |
| --- | --- |
| `CLOSED` | Wait for 20 recorded outcomes. Open when at least 9 of the last 20 fail. |
| `OPEN` | Refuse calls for 10 seconds. The next request starts recovery. |
| `HALF_OPEN` | Allow three probes. Two or three failures reopen the circuit. Otherwise close it and start a fresh window. |

In `aircraft-service` and `maintenance-service` the circuit wraps Spring Retry. One completed
operation contributes one outcome, even when it takes three attempts. A refusal skips retries.
The other services retain their existing single attempt.

## Failure handling

* Connection failures, HTTP 5xx, gRPC `UNAVAILABLE` and expired deadlines count as failures.
* Propagated HTTP 4xx and the domain exceptions used to translate them are ignored. The gRPC
  predicate also checks wrapped causes for request, authorization and lookup errors. A client
  that already returns an empty result for a missing resource completes successfully.
* A refused call throws `CallNotPermittedException` before the client contacts the dependency.
  The HTTP exception handler returns `503 Service Unavailable` with the existing `ErrorDetails`
  format. The call that trips the circuit retains its original error.
* RabbitMQ delivery, Saga compensation and forwarding to another replica are outside these
  circuits. This change adds no fallback data or retries to writes.

## Alternatives and consequences

A single circuit per caller could block healthy dependencies. A circuit per endpoint would take
longer to collect 20 samples on rarely used operations. Grouping by destination and protocol
shares evidence across operations, so one failing endpoint can temporarily block others on
the same client. Lightly used replicas can take longer to detect an outage.

## Verification

Run the following command at the repository root with Java 21.

```sh
./mvnw -pl aircraft-service,airport-service,flight-service,maintenance-service,route-service test -Dtest='*CircuitBreakerTest'
```

The tests load each service's settings and Spring proxies with simulated dependencies. They
cover the 40% to 45% boundary, HTTP 503, recovery in both directions, ignored errors, isolated
destinations and protocols, and accounting across retries. The airport test shortens the
open interval to 50 ms to exercise recovery on the next request.

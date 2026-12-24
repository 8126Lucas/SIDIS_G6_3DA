# ADR-015 · Retry with exponential backoff and jitter

**Date:** December 22, 2026

**Status:** Implemented

**Author:** Gustavo Abrantes (1231121)

**Scope:** WP3, [issue #68](https://github.com/8126Lucas/SIDIS_G6_3DA/issues/68)

## Context

A temporary outage can interrupt a route lookup. If all replicas retry at the same time,
the recovering service receives another burst of requests. Multiple retry layers can also
multiply the number of calls made for one lookup.

## Decision

Use Resilience4j Retry on REST GET and gRPC reads in the five domain services. The group 6
formula gives `2 + (6 mod 3) = 2` total attempts, including the initial request. Each
service configures the policy under `resilience4j.retry.configs.default`.

The initial delay of 1 s, multiplier of 2 and jitter of ±20% are configurable design choices.
The base delay for retry number `n` is `1 s × 2^(n − 1)`. Group 6 therefore observes one
random wait between 800 and 1200 ms. The caller releases its [bulkhead permit](ADR-016-timeout-bulkhead-fallback.md)
before waiting on the same thread. Each retry gets fresh 900 ms REST connect and read timeouts or a fresh
900 ms gRPC deadline. The backoff is additional to the time spent on the two attempts.

| Operation | When to retry |
| --- | --- |
| REST GET | Empty service discovery, connection and read errors other than TLS failures or interruptions, and HTTP 500, 502, 503 or 504. |
| gRPC read | `UNAVAILABLE` or `DEADLINE_EXCEEDED`. Methods delegated to REST use only the REST policy. |
| Route PATCH | Never. The first request may have applied the update even if its response was lost. |

When Eureka returns no instances, the gRPC client reports `UNAVAILABLE` and retries discovery
once. A missing or invalid `grpc.port` is a configuration error and fails immediately.
HTTP 4xx responses, including 408 and 429, and business errors keep their existing handling.
The [circuit breaker](ADR-013-circuit-breakers.md) wraps Retry (aspect orders 100 and 200).
An open circuit blocks the first attempt. Otherwise the circuit sees one final result.
If both attempts fail, the last exception reaches the caller. The load balancer, Apache
HTTP client and gRPC channels have automatic retries disabled.

## Message consumers

Spring AMQP owns the retry loop for each delivery. Its listener policy takes the attempt
limit and delay settings from the same properties. It applies jitter to the exponential
delay without adding a second interceptor. Malformed messages and explicit rejections
skip retries. Exhausted deliveries follow [ADR-014](ADR-014-rabbitmq-dead-letters.md).
The Saga's scheduled command recovery is independent of this per-delivery limit.

## Verification

```sh
./mvnw -pl aircraft-service,airport-service,flight-service,maintenance-service,route-service test -Dtest='*CircuitBreakerTest,RetryPolicyTest'
```

The client tests count requests and check the circuit metrics for recovered and exhausted
calls. `RetryPolicyTest` samples the production interval function without sleeping or making
a third call. [ADR-014](ADR-014-rabbitmq-dead-letters.md#verification) gives the steps to
run the five listener tests with an isolated broker.

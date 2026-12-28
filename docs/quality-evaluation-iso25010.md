# AISafe Flight Management System — Quality Evaluation (ISO/IEC 25010)

WP3, [issue #62](https://github.com/8126Lucas/SIDIS_G6_3DA/issues/62). Covers the characteristics of group variant **Q2** as listed in the issue, **Reliability** (availability) and **Compatibility** (interoperability), plus **Security** and **Performance efficiency**. Every result links to a measurement or a test.

---

## 1. Summary

| Characteristic | Result | Main reason |
| :--- | :--- | :--- |
| **Reliability** (availability, fault tolerance, recoverability) | Good, with one open defect | No accepted Saga was lost in 15 failure runs. A long broker outage can leave slots booked for rejected flights. |
| **Compatibility** (interoperability) | Good where there is a contract | All contract tests pass. One call without a contract is broken: the fuel report always answers `500`. |
| **Security** (confidentiality, authenticity, access control) | Good for the traffic covered | Requests without a valid token, role or certificate were refused. Some infrastructure traffic is still plain text. |
| **Performance efficiency** (time behaviour) | Good with little data | Every service meets the SLO with the initial data. The flight list misses it with 1836 flights. |

| Scenario | Requirement | Result |
| :--- | :--- | :--- |
| [R1](#r1-one-instance-of-a-participant-dies) | At most 1 % of the requests fail in a run | Met in 4 of 5 runs |
| [R2](#r2-the-broker-restarts-with-sagas-in-progress) | At least 10 Sagas in progress all end, no duplicates | **Met** in 4 of 4 runs |
| [R3](#r3-the-broker-is-down-longer-than-the-sagas-wait) | Rejected Sagas leave no booking behind | **Not met** in 1 of 2 runs |
| [R4](#r4-a-participant-is-completely-down) | Accepted Sagas end; normal service within 120 s of Ready | **Met** in the 2 runs that measured it |
| [C1](#c1-services-exchange-messages-under-a-contract) | Both sides of every contract pass | **Met** |
| [C2](#c2-a-new-api-version-does-not-break-old-clients) | v2 clients keep working beside v3 | **Met** |
| [C3](#c3-a-call-without-a-contract) | The consumer can read the provider's answer | **Not met** |
| [S1](#s1-a-request-without-the-right-identity-or-role) | `401` or `403`, never the data | **Met** |
| [S2](#s2-a-client-without-a-certificate-of-the-group) | The connection is refused | **Met** |
| [S3](#s3-credentials-in-traces-and-logs) | No credential leaves the service | **Met** |
| [P1](#p1-normal-load) | 99 % available, 95 % within 500 ms, per service | **Met** with the initial data |
| [P2](#p2-the-same-load-with-more-data) | The same, with 1836 flights | **Not met** (`flight-service`, gateway) |
| [P3](#p3-a-dependency-does-not-answer) | Each attempt stops after 900 ms | **Met** in the tests |

## 2. Method

* Each scenario has the six parts of a quality attribute scenario: source, stimulus, artifact, environment, response and response measure.
* Live measurements ran on 27/12/2026 (times in UTC) on k3d, on **one machine**, with the full Helm environment. The RabbitMQ readiness probe had a local change ([details](failure-experiments.md#3-environment)).
* Tests ran on the same day from a clean copy of commit `5845e65`, with JDK 21: 157 passed, 0 failed, 4 skipped. The skipped ones are `MtlsAmqpTest`, which needs its own broker; scenario S2 checks that connection live.
* The SLO targets come from [slo.md](slo.md). The 1 % limit of R1 uses the same availability target.

## 3. Reliability

Main evidence: [failure experiments](failure-experiments.md), with logs, traces and Grafana captures.

### R1. One instance of a participant dies

| Part | |
| :--- | :--- |
| Source / stimulus | The infrastructure kills one `aircraft-service` pod |
| Artifact | `aircraft-service` (2 replicas) and the Sagas that use it |
| Environment | Reads and flight requests running, 6 to 15 Sagas in progress |
| Response | The other pod answers; the message being handled goes back to the queue |
| Measure | At most 1 % of the requests of a run fail; every Saga ends |
| **Result** | **0 failures in 4 runs, 1.5 % (5 of 340) in the other.** 99.7 % of the 1640 requests in total. 440 of 440 Sagas completed. [Evidence](failure-experiments.md#41-one-of-the-two-instances-one) |

The 5 failures were caused by the gateway scaling down at that moment, not by the pod that was killed.

### R2. The broker restarts with Sagas in progress

| Part | |
| :--- | :--- |
| Source / stimulus | An operator restarts RabbitMQ, or its pod is killed (variant F1) |
| Artifact | RabbitMQ and the SFO Saga |
| Environment | 34 to 41 Sagas in progress; new requests keep coming |
| Response | Requests are still accepted; the orchestrator resends the lost commands |
| Measure | Every Saga ends `SCHEDULED` or compensated, with no duplicates |
| **Result** | **180 of 180 `SCHEDULED`, no duplicates.** Last Saga 39 to 41 s after the fault. [Evidence](failure-experiments.md#51-restart-and-kill) |

### R3. The broker is down longer than the Sagas wait

| Part | |
| :--- | :--- |
| Source / stimulus | RabbitMQ stops for 100 s |
| Artifact | The SFO Saga and its compensation |
| Environment | 38 and 42 Sagas in progress |
| Response | Sagas that run out of attempts are rejected and their bookings released |
| Measure | Every Saga ends; no booking is left behind |
| **Result** | All 90 Sagas ended (44 completed, 46 rejected), but **3 slots stayed booked** in the second run. [Evidence and cause](failure-experiments.md#52-outage-longer-than-the-sagas-wait) |

### R4. A participant is completely down

| Part | |
| :--- | :--- |
| Source / stimulus | All `aircraft-service` pods stop for 40 s |
| Artifact | Gateway, `flight-service` (retry, circuit breaker, fallback), the Sagas |
| Environment | Reads and flight requests running |
| Response | New flight requests get `503` and start no Saga; accepted Sagas wait and finish |
| Measure | Every accepted Saga ends; every request is answered again at most 120 s after the pods are Ready |
| **Result** | 211 of 211 Sagas completed. Normal service **21 and 25 s after Ready, 87 s after the fault**. [Evidence](failure-experiments.md#42-all-instances-all) |

While the service was down almost every aircraft read failed, as expected without a second copy of that data.

## 4. Compatibility

### C1. Services exchange messages under a contract

| Part | |
| :--- | :--- |
| Source / stimulus | A developer changes a message, an endpoint or a `.proto` file |
| Artifact | The contracts in [`contracts/`](../contracts/README.md): JSON Schema and Pact for HTTP and RabbitMQ, Protobuf for gRPC |
| Environment | Build and CI |
| Response | The tests of the provider or the consumer fail before the change is merged |
| Measure | Every contract test passes on both sides; the Pact files in Git match the code |
| **Result** | **33 of 33 tests passed**, and the Pact files generated again were identical to the ones in Git. |

The live system agrees: in the experiments, the gateway and four services completed Sagas over HTTP and AMQP in a [single trace](failure-experiments.md#42-all-instances-all).

### C2. A new API version does not break old clients

| Part | |
| :--- | :--- |
| Source / stimulus | A client still uses `GET /api/flights` (v2) after v3 is published |
| Artifact | `flight-service` |
| Environment | Both versions running |
| Response | v2 keeps its format and announces its end with the `Deprecation`, `Sunset` and `Link` headers; v3 adds pagination |
| Measure | v2 and v3 tests pass |
| **Result** | **3 of 3** in `FlightApiVersioningTest`. The announced end of v2 is 01/07/2027. |

### C3. A call without a contract

| Part | |
| :--- | :--- |
| Source / stimulus | An auditor asks for `GET /api/hangar/analytics/fuel-efficiency` |
| Artifact | `aircraft-service`, which reads the flights from `flight-service` over REST |
| Environment | Normal operation |
| Response | The report is calculated |
| Measure | `200` with the report |
| **Result** | **`500`**, also with only the initial data. `aircraft-service` needs a `range` field that `flight-service` does not send. |

The [contracts page](../contracts/README.md) already says that the other HTTP calls have no contract. This is the kind of error a contract test would have caught.

## 5. Security

### S1. A request without the right identity or role

| Part | |
| :--- | :--- |
| Source / stimulus | Someone calls the API without a token, with a changed token, or without the needed role |
| Artifact | Gateway and business services |
| Environment | Live cluster |
| Response | The request is refused |
| Measure | `401` without a valid token, `403` without the role |
| **Result** | **As expected in all 4 cases** ([live check](observability/quality/security-live-check.txt)). The 52 `*JwtSecurityTest` tests also pass; they include expired tokens, another issuer and another audience. |

All roles and endpoints: [access matrix](security-access-matrix.md).

### S2. A client without a certificate of the group

| Part | |
| :--- | :--- |
| Source / stimulus | A program inside the network connects directly to a service or to RabbitMQ |
| Artifact | `aircraft-service` and RabbitMQ (live); the five services (tests) |
| Environment | Live cluster with mTLS |
| Response | The TLS handshake fails |
| Measure | No connection without a certificate signed by the group's CA |
| **Result** | **Refused** with the alert `certificate required` in both; RabbitMQ has no plain AMQP port ([live check](observability/quality/security-live-check.txt)). The 36 `Mtls*Test` tests that ran also pass. |

### S3. Credentials in traces and logs

| Part | |
| :--- | :--- |
| Source / stimulus | A request or an error message contains a token or a password |
| Artifact | The trace and log exporters |
| Environment | Normal operation |
| Response | The value is replaced with `[REDACTED]` before it is sent |
| Measure | No credential in the exported data |
| **Result** | **5 of 5** in `SensitiveDataMaskingTest`. Details and retention: [RGPD section](observability-tracing-and-logs.md#4-rgpd). Personal data and erasure: [ADR-017](architecture/decisions/ADR-017-rgpd-erasure-and-immutable-events.md). |

## 6. Performance efficiency

Load of P1 and P2: `scripts/slo-load-test.py`, 10 threads for 120 s, reading five lists through the gateway and one from Eureka.

### P1. Normal load

| Part | |
| :--- | :--- |
| Source / stimulus | 10 clients read lists without pause |
| Artifact | Gateway, the five business services and Eureka |
| Environment | Initial data (6 flights) |
| Response | The lists are returned |
| Measure | At least 99 % without `5xx` and 95 % within 500 ms, per service |
| **Result** | **Met by all 7.** 100 % available. Within 500 ms: 95.3 % (`airport-service`) to 100 %, gateway 99.9 %. [Report](observability/quality/slo-run-initial-data.md); the [first run of the group](slo-results.md) on the same day was also OK. |

### P2. The same load with more data

| Part | |
| :--- | :--- |
| Source / stimulus | The same 10 clients |
| Artifact | `GET /api/flights` |
| Environment | 1836 flights, created by the failure experiments |
| Response | The lists are returned |
| Measure | The same as P1 |
| **Result** | 100 % available, but **0 % of the `flight-service` answers and 78.7 % of the gateway's within 500 ms**. [Report](observability/quality/slo-run-1836-flights.md) |

After the initial data was restored (which also restarts the services), the same test passed 10 minutes later. The list has no pagination, so each answer had 1836 flights (320 kB) and took about 0.5 s even without load. `GET /api/v3/flights` returns pages of at most 100, but it still loads every flight before cutting the page.

During this run the autoscaler took the gateway from 2 to 5 replicas. That did not help, because the slow part is `flight-service`.

### P3. A dependency does not answer

| Part | |
| :--- | :--- |
| Source / stimulus | A service accepts the connection and never answers |
| Artifact | The REST clients of `flight-service` and `route-service` |
| Environment | Integration test with a slow server |
| Response | The attempt is cancelled |
| Measure | Connect and read timeouts of 900 ms |
| **Result** | **3 of 3** in `RestTimeoutTest`. The gateway is the exception: it has no timeout, and in experiment 1 some reads waited more than 15 s. |

## 7. Group 6 values: configured and observed

| Value | Observed | Where |
| :--- | :--- | :--- |
| 2 attempts | 59 to 62 calls per run failed after the retry with the service down; some calls succeeded on the 2nd attempt with one pod down | [Experiment 1](failure-experiments.md#42-all-instances-all), `RetryPolicyTest` |
| Circuit breaker 45 %, 16 calls | Opened, cut 17 to 23 calls per run and closed again. The exact threshold (closed at 7 of 16, open at 8 of 16) is checked by the test | [Experiment 1](failure-experiments.md#42-all-instances-all), `FlightCircuitBreakerTest` |
| Timeout 900 ms | Tests only; not isolated in the live experiments | `RestTimeoutTest` |
| Durable queues | The 8 Saga queues are durable quorum queues, live in RabbitMQ | [Experiment 2](failure-experiments.md#5-experiment-2-f1-rabbitmq-restarts-with-at-least-10-sagas-in-progress) |
| Persistent messages | Quorum queues write every message to disk, but **the RabbitMQ pod has no persistent volume**, so a new pod starts empty. The Sagas recover because they resend | [Limits](failure-experiments.md#7-limits-of-these-results) |

## 8. Trade-offs

* **Availability over an immediate answer.** Flight requests are accepted with `202` while the broker is down. In exchange, the client has to ask for the result later, and about 40 s can pass before it is known.
* **Correctness over availability.** If the route or the aircraft cannot be read, the request is refused with `503` instead of scheduling with missing data ([ADR-016](architecture/decisions/ADR-016-timeout-bulkhead-fallback.md)).
* **Security over simplicity.** mTLS on every service port means Kubernetes cannot call the readiness endpoint of the business services, so a pod without a database or broker still receives traffic.

## 9. What to improve, by priority

1. **Fuel report (C3):** send `range`, or read it from the aircraft model, and add a contract test for that call.
2. **Slots left booked (R3):** resend the slot release until it gets a reply.
3. **Flight list (P2):** page in the query itself and move the clients to v3.
4. **Gateway (R1, P3):** set a timeout and wait a few seconds before a pod stops.
5. **RabbitMQ (section 7):** add a persistent volume.

## 10. Limits of this evaluation

* One machine for everything, including the load generator. The five-PC deployment was not measured.
* The load test only reads lists, for two minutes. It says nothing about writes or long periods.
* Security was checked for known cases. There was no penetration test.
* Traffic to Eureka, Keycloak, PostgreSQL, Redis, Jaeger and Loki is not encrypted ([full list](security-mtls-and-secrets.md#1-what-is-encrypted)).

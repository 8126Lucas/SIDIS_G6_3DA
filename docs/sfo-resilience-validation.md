# SFO and resilience validation

[Issue #71](https://github.com/8126Lucas/SIDIS_G6_3DA/issues/71) covers the [SFO Saga](wp1-sagas.md)
and the WP3 protections used when a dependency fails.

## Results on December 25, 2026

All **134 selected tests passed** in 27 suites. Surefire reported zero failures, errors or
skipped tests. The run used Windows, Maven 3.9.16 and JDK 25 targeting Java 21.

| Module | Suites | Passed |
| --- | ---: | ---: |
| aircraft-service | 7 | 27 |
| airport-service | 3 | 27 |
| route-service | 3 | 12 |
| flight-service | 11 | 53 |
| maintenance-service | 3 | 15 |
| **Total** | **27** | **134** |

The [broker tests](../flight-service/src/test/java/com/sidis/flightservice/Saga/SfoBrokerIntegrationTest.java)
run the flight orchestrator, H2 transactions, AMQP publisher and reply listener against real RabbitMQ.
The test supplies route and aircraft reference data and plays the three remote participants.
Separate tests exercise the participant listeners and their persistence. The
[outage test](../flight-service/src/test/java/com/sidis/flightservice/Saga/SfoDependencyFailureTest.java)
uses a controlled HTTP response with the production Resilience4j proxies.
The separate gateway, Jaeger and Loki test from [issue #60](observability-tracing-and-logs.md#7-saga-traces-sfo)
requires the deployed services and is outside this run.

## Reproduce the run

From the repository root in Windows PowerShell, with Docker running and `JAVA_HOME` pointing to a
JDK that can compile Java 21, run the following command.

```powershell
.\scripts\test-sfo-resilience.ps1
```

The [script](../scripts/test-sfo-resilience.ps1) starts PostgreSQL 15 and RabbitMQ 3.12 in
disposable containers on random loopback ports. It runs the aircraft tests against PostgreSQL
and uses embedded databases for the other persistence tests. The script checks fresh Surefire
reports for failures and skips, then stops the containers. Each module writes its reports to
`target/surefire-reports/TEST-*.xml`.

The broker tests use production queue names. In [CI](../.github/workflows/ci.yml), the
`java-tests` job starts a separate RabbitMQ container and passes its assigned AMQP port to
Maven via `SIDIS_TEST_RABBIT_PORT`. It checks that both broker suites ran without skips.
When running them separately, set
`SIDIS_TEST_RABBIT_PORT` to the AMQP port of an **empty, disposable broker**.
Without that variable JUnit skips both broker suites.

## What the tests verify

| Scenario | Evidence |
| --- | --- |
| Normal scheduling and duplicate delivery | `SfoBrokerIntegrationTest` sends the same route confirmation twice. The orchestrator sends one slot command. After the aircraft confirmation the database shows `COMPLETED` and `SCHEDULED`. The reply DLQ stays empty. |
| R0 night curfew | `SfoAirportListenerTest` exercises opening hours, overnight windows, a 24-hour airport and duplicate requests. A forbidden departure produces `CURFEW` without booking a slot. The broker test checks that this reply rejects the flight in T2 without an aircraft or release command. |
| T3 compensation | After `AIRCRAFT_REJECTED`, the broker test checks `RELEASE_SLOT` for the same Saga and a still-pending flight. Only `SLOT_RELEASED` allows the final rejection. The original `TURNAROUND` reason survives. |
| Lost route reply | The broker test consumes the validation command without replying. With two manual recovery ticks, a zero wait and a test limit of two sends, the retrier resends the command, then rejects the flight with `TIMEOUT_ROUTE_VALIDATION`. This recovery limit is independent of WP3 retry. |
| Idempotency and rollback | `SfoRouteListenerTest` checks concurrent commands. Airport and aircraft tests cover replay and ownership. `SfoReplyPersistenceTest` checks transactional deduplication. `SfoSagaMetricsTest` checks that rolled-back and repeated transitions do not inflate counts. |
| Unavailable route before T1 | `SfoDependencyFailureTest` sends a request through MockMvc and the real REST client proxy. Two HTTP 503 responses count as one failed operation. An open circuit blocks the next request. Neither request creates a flight, Saga or command. |
| Timeouts, saturation and fallback | `RestTimeoutTest` uses a slow HTTP server. The gRPC adapter tests leave an RPC pending. The circuit breaker tests verify HTTP 503, independent bulkheads, restored capacity and recovery through half-open probes. |
| Dead letters | `DeadLetterIntegrationTest` checks recovery after a transient fault, exhausted retries, explicit rejection, malformed JSON and routing to each participant's DLQ. It checks the original body and a single `x-death` entry for the rejected delivery. |

## Group 6 parameters

| Parameter | Calculation | Check |
| --- | --- | --- |
| Turnaround | `30 + 6 = 36` minutes | `SfoAircraftPersistenceTest` rejects a 35-minute gap and accepts 36 minutes on either side of an existing booking. |
| Snapshot interval | `5 + (6 mod 7) = 11` events | `EventStoreImplTest.shouldCreateSnapshotAtVersion11` checks the stored snapshot version. |
| Attempts | `2 + (6 mod 3) = 2` | `RetryPolicyTest` checks the initial call plus one retry, exponential backoff and jitter. The configured interval function returns a first wait between 800 and 1200 ms. |
| Circuit threshold | `40 + 5 × (6 mod 5) = 45%` | `FlightCircuitBreakerTest` keeps the circuit closed at 7/16 failures and opens it at 8/16. |
| Circuit window | `10 + 6 = 16` calls | All five services configure a 16-call window and require 16 calls before evaluating the failure rate. |
| Timeout | `800 + 50 × (6 mod 4) = 900` ms | The five services configure 900 ms for each REST connect and read phase and for each gRPC attempt where applicable. |

The [bulkhead](architecture/decisions/ADR-016-timeout-bulkhead-fallback.md) allows ten concurrent attempts
per replica, destination and protocol. This is a local design choice. F1 specifies a separate
[broker restart experiment](https://github.com/8126Lucas/SIDIS_G6_3DA/issues/62) with at least ten Sagas in progress. Its results are in [failure-experiments.md](failure-experiments.md).

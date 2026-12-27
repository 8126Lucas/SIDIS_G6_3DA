# AISafe Flight Management System — Observability: Metrics, Health Checks, Dashboards and Alerts

WP2, issue #61. Decision and alternatives: [ADR-018](architecture/decisions/ADR-018-metrics-dashboards-and-alerts-as-code.md). Traces and logs: [observability-tracing-and-logs.md](observability-tracing-and-logs.md).

---

## 1. Overview

| Piece | Where (source of truth) | Used by |
| :--- | :--- | :--- |
| Health groups (liveness, readiness) | `application.properties` of every service | Kubernetes probes, operators |
| HTTP latency histogram (500 ms bucket) | `application.properties` of the gateway and the 5 business services | dashboard, p95 alert |
| Grafana dashboards | `deploy/helm/sidis/files/dashboards/*.json` | Compose (mounted) and Helm (ConfigMap `grafana-dashboards`) |
| Grafana dashboard provider | `grafana/provisioning/dashboards/dashboards.yaml` (Helm: same text in `monitoring.yaml`) | Grafana |
| Alert rules | `deploy/helm/sidis/files/alerts/sidis.rules.yml` | Compose (mounted) and Helm (ConfigMap `prometheus-rules`) |
| Alert rule tests | `deploy/helm/sidis/files/alerts/sidis.rules.test.yml` | `promtool test rules` |
| RabbitMQ metrics over mTLS | `rabbitmq/20-tls.conf` (Helm copy `files/20-tls.conf`) | Prometheus jobs `rabbitmq`, `rabbitmq-queues` |

The dashboards and rules live inside the Helm chart because Helm can only read files inside the chart. Docker Compose mounts the same folders, so there is one copy of each.

```
gateway + 5 services ──/actuator/prometheus (HTTPS, mTLS)──┐
RabbitMQ nodes ────────/metrics, /metrics/detailed (HTTPS, mTLS, :15691)──┤
                                                            ▼
                                   Prometheus (:9090) ── evaluates sidis.rules.yml every 15 s
                                                            ▼
                                   Grafana (:3000): folder "SIDIS" (3 dashboards) + Alerting view of the rules
```

## 2. Health checks (liveness and readiness)

Every service turns on the Kubernetes probe groups (`management.endpoint.health.probes.enabled=true`), also outside Kubernetes:

| Service | `/actuator/health/liveness` | `/actuator/health/readiness` |
| :--- | :--- | :--- |
| aircraft, airport, flight, maintenance, route | `livenessState` | `readinessState`, `db` (PostgreSQL), `rabbit` (RabbitMQ) |
| gateway, discovery | `livenessState` | `readinessState` |

* **Liveness depends on nothing external.** A database or a broker that is down is not fixed by restarting the pod. If liveness checked them, Kubernetes would restart every pod at the same time during a database outage.
* **Readiness depends on the database and the broker.** If one of them is down, the instance leaves the load balancing until it is back. Redis is not part of readiness: the ticket names the database and the broker, and a Redis outage only affects the read side.
* **Readiness shows its components** (`show-components=always`, without details), so `curl …/actuator/health/readiness` tells which dependency is down:

```json
{"status":"DOWN","components":{"db":{"status":"UP"},"rabbit":{"status":"DOWN"},"readinessState":{"status":"UP"}}}
```

A `DOWN` status answers HTTP `503`, an `UP` status answers `200`.

**Kubernetes:** the gateway and the discovery nodes are probed by HTTP on these paths. The five business services are probed by TCP (`probe: tcp` in `values.yaml`), because they require a client certificate (`client-auth=need`) and the kubelet has none. So in Kubernetes their readiness group is not used yet: a pod whose broker is down still receives traffic. Using it needs a management port without mTLS (the chart already accepts `managementPort`). See section 8.

### How it is tested

`HealthProbesTest` in each of the five business services (CI job `java-tests`, needs PostgreSQL on `localhost:5432` like the other tests). It loads the real `application.properties` of the service with the `test` profile and points RabbitMQ to port 1, where nothing listens (a stopped broker):

* `brokerDownTakesReadinessDownAndKeepsLivenessUp`: liveness `200 UP`; readiness `503 DOWN` with `rabbit` `DOWN` and `db` `UP`.
* `livenessDependsOnNothingExternal` and `readinessDependsOnTheDatabaseAndTheBroker` check the members of each group.

## 3. Metrics

### 3.1. HTTP latency histogram

Spring Boot records every HTTP request in `http.server.requests` (Prometheus: `http_server_requests_seconds_*`), with the tags `application`, `method`, `uri`, `status`, `outcome` and `exception`. The gateway and the five business services publish it as a histogram with fixed bucket bounds:

```properties
management.metrics.distribution.slo.http.server.requests=25ms,50ms,100ms,200ms,300ms,400ms,500ms,750ms,1s,2s,5s
```

* **One bound is exactly 500 ms**, the SLO and the alert threshold. The share of requests that took up to 500 ms (bucket `le="0.5"`) is exact, and "p95 > 500 ms" is the same as "less than 95 % of the requests took up to 500 ms".
* **p50/p95/p99 are estimates.** Prometheus interpolates between two bounds, so the bounds are closer together around 500 ms (300, 400, 500, 750 ms).
* **Why not `percentiles-histogram=true`:** it creates 66 buckets per time series and none of them is 500 ms (the closest are 447 and 537 ms), see [ADR-018](architecture/decisions/ADR-018-metrics-dashboards-and-alerts-as-code.md).
* Requests to `/actuator/**` (Prometheus scrape, probes) are recorded but the dashboards and the alert leave them out.

### 3.2. Circuit breakers (Resilience4j)

`resilience4j-spring-boot3` publishes, per circuit breaker (`name`: `routeRest`, `routeGrpc`, `flightRest`, `aircraftRest`, `aircraftGrpc`, `airportRest`):

* `resilience4j_circuitbreaker_state{state="closed|open|half_open|forced_open|disabled|metrics_only"}`: `1` for the current state, `0` for the others;
* `resilience4j_circuitbreaker_failure_rate`, `resilience4j_circuitbreaker_calls_seconds_count{kind="successful|failed|ignored"}`.

The configuration is in [ADR-013](architecture/decisions/ADR-013-circuit-breakers.md): 45 % failures over a count-based window of 16 calls, 10 s in open state, 3 calls in half-open.

### 3.3. RabbitMQ

The `rabbitmq_prometheus` plugin (enabled in the `rabbitmq:3.12-management-alpine` image) is read over **HTTPS with mTLS on port `15691`** (`rabbitmq/20-tls.conf`):

* the Prometheus presents `prometheus.crt`; a scrape without a client certificate gets `certificate required`;
* the plain listener `15692` cannot be turned off in RabbitMQ 3.12, so it is bound to `127.0.0.1` and only reachable from inside the container or pod.

Two jobs read each node:

| Job | Path | Metrics |
| :--- | :--- | :--- |
| `rabbitmq` | `/metrics` | Node totals: `rabbitmq_global_messages_received_total`, `…_delivered_total`, `…_redelivered_total`, `…_dead_lettered_*_total`, `rabbitmq_connections` |
| `rabbitmq-queues` | `/metrics/detailed?family=queue_coarse_metrics&family=queue_consumer_count` | Per queue (`queue`, `vhost` labels): `rabbitmq_detailed_queue_messages_ready`, `…_messages_unacked`, `…_messages`, `…_consumers` |

The dashboard groups by queue with `max by (queue)`, so a queue is not counted twice if more than one node of the cluster reports it.

### 3.4. Sagas (SFO)

`flight-service` publishes these counters and timers (`SfoSagaMetrics`, defined in [wp1-sagas.md](wp1-sagas.md#sfo-metrics)). They start at zero in every replica:

* `saga_started_total`, `saga_completed_total`;
* `saga_compensated_total{reason="…"}`: 14 fixed reasons. The curfew (rule R0: departure outside the opening hours of the origin airport) is `CURFEW`;
* `saga_duration_seconds_count`, `…_sum` and `…_max`, with `outcome="completed"` or `"compensated"`. There is no histogram, so only the mean and the maximum are available, not a p95.

Only flights scheduled with `POST /api/v3/flights` start a Saga. The older `POST /api/flights/scheduled` does not change these metrics.

### 3.5. Where Prometheus finds its targets

| | Docker Compose (`prometheus.yml`) | Kubernetes (Helm `monitoring.yaml`) |
| :--- | :--- | :--- |
| Services | Eureka (`eureka_sd_configs`), HTTPS for secure instances | **Kubernetes pod discovery** (`kubernetes_sd_configs`, role `pod`), one job per service, pods with the `prometheus.io/scrape` annotation, labels `app`, `pod`, `namespace` |
| RabbitMQ | `rabbitmq-1:15691`, `rabbitmq-2:15693`, `rabbitmq-3:15694`; the names resolve to `IP_PC5`/`IP_PC3` through `extra_hosts` in `docker-compose.yml` and are in the RabbitMQ certificate | `rabbitmq:15691` (Service port `metrics`), `server_name` `rabbitmq.<namespace>.svc.cluster.local` |
| Rules | `/etc/prometheus/rules/*.rules.yml`, mounted from `deploy/helm/sidis/files/alerts` | ConfigMap `prometheus-rules` |
| Intervals | scrape and rule evaluation every 15 s | same |

Prometheus `expand-env` only replaces variables in `external_labels`, not in targets. That is why the RabbitMQ targets are host names and not `${IP_PC5}`.

In Compose the `application` label of the service metrics is the Eureka application name (upper case, e.g. `AIRCRAFT-SERVICE`). In Kubernetes it is `spring.application.name` (lower case). The dashboards and rules work with both.

In Helm the Prometheus pod restarts when `prometheus.yml` or the rules change (`checksum/config`, `checksum/rules`), Grafana restarts when a dashboard changes (`checksum/dashboards`), and RabbitMQ restarts when `20-tls.conf` changes (`checksum/config`). Prometheus and Grafana only read these files at start.

## 4. Dashboards

All three are in the Grafana folder **SIDIS**, provisioned from JSON. Changes made in the UI are not saved (`allowUiUpdates: false`): change the JSON and restart Grafana (Compose) or run `helm upgrade` (Kubernetes).

### 4.1. SIDIS - Serviços (HTTP) (`sidis-services.json`)

Filter: **Serviço** (one, several or all). `/actuator/**` is left out of every panel.

| Panel | Query (simplified) |
| :--- | :--- |
| Pedidos por segundo | `sum(rate(http_server_requests_seconds_count[…]))` |
| Erros 5xx | `5xx / all`, in % (orange from 1 %, red from 5 %) |
| Latência p95 | `histogram_quantile(0.95, …)`, red from 500 ms |
| Pedidos até 500 ms | `bucket{le="0.5"} / all`, in %; below 95 % the p95 is above 500 ms |
| Pedidos por segundo / Erros 5xx / Respostas 4xx, por serviço | the same, `by (application)` |
| Latência - *service* | p50, p95 and p99 of each service (one panel per service), dashed line at 500 ms |
| Endpoints mais lentos | top 10 endpoints by p95 over the last 5 minutes |

![Services dashboard during the p95 experiment](observability/metrics/dashboard-services.png)

*Recorded during the p95 experiment of section 6.3: Redis frozen from 19:27:54, the p95 of `aircraft-service` goes to 5 s and `GET /api/hangar/aircraft/{registrationNumber}` is the slowest endpoint. The 5xx peak before it is the circuit breaker experiment (503 while open).*

### 4.2. SIDIS - RabbitMQ (filas) (`sidis-rabbitmq.json`)

Filter: **Fila**. The dead-letter queues are recognised by their `.dlq` suffix ([ADR-014](architecture/decisions/ADR-014-rabbitmq-dead-letters.md)).

| Panel | What it shows |
| :--- | :--- |
| Mensagens à espera | messages ready in the work queues (DLQs excluded) |
| Por confirmar (unacked) | messages delivered and not yet acknowledged |
| Mensagens nas DLQ | messages in the dead-letter queues; red from 1 |
| Filas de trabalho sem consumidor | work queues with 0 consumers (messages pile up until the service is back) |
| Mensagens à espera por fila / Por confirmar por fila / DLQ por fila | the same, per queue |
| Débito do broker | published, delivered, redelivered and dead-lettered messages per second |
| Estado das filas | table: ready, unacked and consumers of every queue |

![RabbitMQ dashboard](observability/metrics/dashboard-rabbitmq.png)

*Recorded against a RabbitMQ with `rabbitmq/20-tls.conf`, scraped over mTLS, with two demonstration queues (`demo.sync.queue` with 12 messages and no consumer, `demo.sync.queue.dlq` with 1 message). The numbers match `rabbitmqctl list_queues`.*

### 4.3. SIDIS - Sagas (SFO) (`sidis-sagas.json`)

The counts are sums over all the replicas of `flight-service`.

| Panel | What it shows |
| :--- | :--- |
| Sagas iniciadas / concluídas / compensadas | totals in the time range of the dashboard |
| Taxa de compensação (5 min) | compensated / finished in the last 5 minutes; red from 5 %; "sem Sagas" when none finished |
| Sagas por minuto | started, completed and compensated per minute |
| Compensações por motivo | compensations of the last 5 minutes by reason, with `CURFEW (R0)` in purple |
| Taxa de compensação | the same rate over time, with a dashed line at the 5 % of the alert |
| Duração das Sagas | mean of the last 5 minutes and recent maximum, completed and compensated |
| Compensações por motivo no período | table with the 14 reasons and their meaning, including the ones at 0 |

Prometheus extrapolates `increase()` to the edges of the time range, so a total can differ from the real count by 1 or 2 (54 instead of 53 in the image). The exact value is the counter itself, `sum(saga_started_total)`.

![Saga dashboard](observability/metrics/dashboard-sagas.png)

*Recorded after 53 Sagas with known results: 40 completed, 6 `CURFEW`, 3 `SLOT_TAKEN`, 2 `AIRPORT_NOT_CERTIFIED` and 2 `TURNAROUND`. The curves on the left, with timeouts and durations above 2 minutes, are the end of an earlier test with RabbitMQ stopped.*

## 5. Alerts

The rules are evaluated by Prometheus every 15 seconds. Their state (inactive, pending, firing) is visible in Prometheus (`/alerts`) and in Grafana (**Alerting → Alert rules**, section *Mimir / Cortex / Loki*, read-only). There is no Alertmanager, so no e-mail or chat notification is sent (section 8).

| Alert | Expression | For | Severity |
| :--- | :--- | :--- | :--- |
| `SidisLatencyP95Above500ms` | `histogram_quantile(0.95, sum by (le, application) (rate(http_server_requests_seconds_bucket{uri!~"/actuator.*"}[5m]))) > 0.5` | 5 min | warning |
| `SidisCircuitBreakerOpen` | `sum without (state) (resilience4j_circuitbreaker_state{state=~"open\|half_open\|forced_open"}) > 0` | 1 min | critical |
| `SidisSagaCompensationRateAbove5Percent` | `sum(increase(saga_duration_seconds_count{outcome="compensated"}[5m])) / sum(increase(saga_duration_seconds_count[5m])) > 0.05`, only when at least one Saga finished | none | warning |

**Why the circuit breaker alert counts `half_open`:** an open circuit breaker goes to `half_open` after 10 s, and back to `open` if the test calls fail. An expression on `state="open"` alone would restart the one-minute count at every recovery attempt and never fire while the destination stays down. Summing the three states (without the `state` label) keeps one series per circuit breaker that stays `1` until it closes.

**Why the Saga alert has no `for`:** the 5 minutes of the requirement are the window of `increase`. A `for` on top of it would delay the alert beyond 5 minutes. The rate counts finished Sagas (completed + compensated), so Sagas still in progress do not change it.

### 5.1. Runbook

#### SidisLatencyP95Above500ms

**Meaning:** more than 5 % of the HTTP requests of one service took longer than 500 ms, for 5 minutes.

1. Open the dashboard **SIDIS - Serviços (HTTP)**, select the service from the alert label `application`, and look at **Endpoints mais lentos**: is it one endpoint or all of them?
2. One endpoint: open a slow request in Jaeger (Grafana → Explore → Jaeger, service and operation of that endpoint, *Min Duration* 500ms). The longest span shows where the time goes: a REST or gRPC call to another service, the database, Redis or RabbitMQ.
3. All endpoints of the service:
   * `curl -k https://<host>:<port>/actuator/health/readiness` (with a client certificate under `mtls`): is `db` or `rabbit` down?
   * Check the circuit breakers of the service (alert `SidisCircuitBreakerOpen`): calls that time out before a circuit opens make every request slow.
   * Check CPU and memory of the container (`docker stats`, `kubectl top pod`), and the JVM metrics of the service (`jvm_memory_used_bytes`, `jvm_gc_pause_seconds`).
4. A dependency in the latency path that hangs (database, Redis) makes the requests wait for its timeout. Fix or restart the dependency; the p95 goes back down within 5 minutes (the alert window).

#### SidisCircuitBreakerOpen

**Meaning:** the circuit breaker `name` of `application` has not closed for more than 1 minute; the calls to that destination are being cut (`503` or fallback) instead of attempted.

1. The name tells the destination: `routeRest`/`routeGrpc` → route-service, `flightRest` → flight-service, `aircraftRest`/`aircraftGrpc` → aircraft-service, `airportRest` → airport-service.
2. Is the destination running and registered? Eureka (`http://<IP_PC1>:8761`) or `kubectl -n sidis get pods`. A destination that is not registered gives `No instances available in Eureka for service: …`.
3. Is it ready? `…/actuator/health/readiness` of the destination; if it is `DOWN`, follow the component that is down.
4. Look at the errors in Loki: `{service_name="<application>"} |= "<name>"` or the 5xx of the caller in the services dashboard.
5. When the destination is back, the next call after the 10 s wait puts the circuit breaker in `half_open`; if its 3 test calls succeed it closes and the alert clears.

#### SidisSagaCompensationRateAbove5Percent

**Meaning:** more than 5 % of the SFO Sagas that finished in the last 5 minutes were compensated: the flight was rejected and the steps already done were undone.

1. Open the dashboard **SIDIS - Sagas (SFO)** and look at **Compensações por motivo**. The reason tells where to look.
2. How many Sagas are there? With few Sagas one rejection is enough (1 in 10 is 10 %). A single `CURFEW` or `SLOT_TAKEN` is a rejected request, not a failure of the system.
3. **`TIMEOUT_ROUTE_VALIDATION`, `TIMEOUT_SLOT_RESERVATION`** (a participant did not answer): this is a failure.
   * Is RabbitMQ up, and do the work queues have consumers? Dashboard **SIDIS - RabbitMQ (filas)**: *Filas de trabalho sem consumidor*, *Mensagens nas DLQ*.
   * Are `route-service` and `airport-service` ready?
   * After a broker failure, check that no slot stayed reserved for a rejected flight: compare `sfo_departure_slots` (`airport_db`) with the `REJECTED` Sagas in `sfo_saga` (`flight_db`).
4. **`AIRPORT_NOT_CERTIFIED`, `AIRPORT_NOT_OPERATIONAL`, `ROUTE_NOT_ACTIVE`, `AIRCRAFT_UNAVAILABLE`**: check the data of that airport, route or aircraft (expired certification, closed airport, aircraft in maintenance).
5. **`CURFEW`, `SLOT_TAKEN`, `TURNAROUND`**: the requests break a business rule. Many of them together point to a client or a planner that sends wrong times.
6. One Saga in detail: `{service_name=~".+"} |= "<sagaId>"` in Loki shows its steps in every service.
7. The alert clears by itself when the rate is back at 5 % or less, at most 5 minutes after the last compensation.

## 6. How it was verified

### 6.1. Rule tests (promtool)

```bash
promtool check rules deploy/helm/sidis/files/alerts/sidis.rules.yml
promtool test rules deploy/helm/sidis/files/alerts/sidis.rules.test.yml
# without promtool installed:
docker run --rm --entrypoint promtool -v "$PWD/deploy/helm/sidis/files/alerts:/r" -w /r prom/prometheus:v2.53.0 test rules sidis.rules.test.yml
```

The tests fire each alert on purpose with synthetic series and check the cases at the limit:

* p95: a service with 90 % of the requests up to 500 ms fires after 5 minutes (p95 625 ms); a service with exactly 95 % does not; slow `/actuator` requests do not.
* circuit breaker: open → half_open → open for 90 s fires; open for 45 s then closed does not.

* Sagas: 6 % compensated, adding up two replicas, fires, and clears after the compensations stop; exactly 5 % does not; no finished Sagas does not; the restart of a replica does not.

The tests were checked against five broken versions of the rules, and each one makes them fail: the circuit breaker rule on `state="open"` only, the p95 rule without the `/actuator` filter, and the Saga rule with `>=`, with the compensations of one replica only, and without the 5-minute window.

### 6.2. Circuit breaker alert, live

23 Dec 2026, `aircraft-service` (test profile) with a real Keycloak token, route-service not running, Prometheus with `sidis.rules.yml`:

1. `GET /api/hangar/aircraft/{reg}/compatible-routes` 16 times: 16 failures (`No instances available in Eureka for service: route-service`, `409`), failure rate 100 %, `routeGrpc` **open**; the next calls answer `503`.
2. One call every 4 s: the circuit breaker alternates `open` and `half_open`; the alert goes **pending** at 24 s and **firing** at 80 s, without resetting on the `half_open` samples.

### 6.3. p95 alert, live

Same setup, Redis of `aircraft-service` frozen with `docker pause` (reads hang until the Redis client timeout), one `GET /api/hangar/aircraft/{reg}` every 2 s:

| Time | Event |
| :--- | :--- |
| 19:27:54 | Redis frozen; p95 24 ms |
| 19:29:26 | first slow requests finish; p95 5 s (the highest bound) |
| 19:29:43 | alert **pending** |
| 19:34:50 | alert **firing** (5 minutes later) |
| 19:34:50 | Redis back; `GET` answers `200` in 6 ms |

The test was run a second time (Redis frozen at 19:40:46, rule pending at 19:42:33, firing at 19:47:28) with the same result; the first image below is from that second run.

![Both alerts firing](observability/metrics/alerts-firing.png)

![p95 alert back to normal, circuit breaker still open](observability/metrics/alerts-p95-resolved.png)

*Grafana → Alerting → Alert rules. First image: both rules firing. Second image: a few minutes after Redis was back, the p95 rule is normal again; the circuit breaker rule is still firing because route-service was never started.*

### 6.4. Saga metrics and compensation alert, live

27 Dec 2026, k3d cluster with the Helm chart (5 pods of `flight-service`, one of them canary). The RabbitMQ readiness probe was changed in the test copy of the chart (section 8). Every Saga was sent with a known expected result.

**Counters:** 53 Sagas (40 completed, 6 `CURFEW`, 3 `SLOT_TAKEN`, 2 `AIRPORT_NOT_CERTIFIED`, 2 `TURNAROUND`). Each counter went up by exactly the number sent.

**Alert** (UTC):

| Time | Event |
| :--- | :--- |
| 20:34:09 | 40 valid Sagas; rate 0 %, alert **inactive** |
| 20:34:57 | 1 valid Saga and 6 with departure at 03:00 (`CURFEW`) |
| 20:35:30 | alert **firing**; the rate settles at 12.6 % |
| 20:40:31 | 5 minutes without new compensations; alert **inactive** |

![Compensation alert firing in Prometheus](observability/metrics/alert-sagas-firing.png)

![Saga dashboard while the alert was firing](observability/metrics/dashboard-sagas-alert.png)

**Postman collections**, run with Newman against the same cluster. The counters were read before and after each run:

| Collection | Compared | Result |
| :--- | :--- | :--- |
| `SIDIS HTTP Tests` (CI) | 70 requests through the gateway, by status code | all equal; it starts no Sagas |
| `AISafe-Global-System` | requests through the gateway, by status code | all equal |
| `AISafe-Global-System`, *Journey 3* (3 runs) | per run: 2 Sagas started, 1 completed, 1 `CURFEW` | all equal |

The failed assertions of the global collection are explained in [postman/README.md](postman/README.md).

### 6.5. Configuration checks

* `helm lint` and `helm template` of the chart: ConfigMaps `grafana-dashboards`, `grafana-dashboard-provider` and `prometheus-rules` (rules only, without the test file), volumes and checksums.
* `promtool check config` of the Compose `prometheus.yml` and of the one rendered by Helm.
* `docker compose config` with all profiles.
* Every query of the HTTP and RabbitMQ dashboards was run through Grafana's `/api/ds/query` against live data, without errors. The queries of the Saga dashboard were run in Prometheus and checked in Grafana.

## 7. Useful PromQL queries (Grafana → Explore → Prometheus)

| Question | Query |
| :--- | :--- |
| p95 per service, last 5 min | `histogram_quantile(0.95, sum by (le, application) (rate(http_server_requests_seconds_bucket{uri!~"/actuator.*"}[5m])))` |
| Share of requests up to 500 ms | `sum by (application) (rate(http_server_requests_seconds_bucket{le="0.5",uri!~"/actuator.*"}[5m])) / sum by (application) (rate(http_server_requests_seconds_count{uri!~"/actuator.*"}[5m]))` |
| Circuit breakers not closed | `sum without (state) (resilience4j_circuitbreaker_state{state=~"open\|half_open\|forced_open"}) > 0` |
| Messages in the DLQs | `max by (queue) (rabbitmq_detailed_queue_messages{queue=~".+\\.dlq"}) > 0` |
| Sagas by result since the pods started | `sum by (outcome) (saga_duration_seconds_count)` |
| Compensations by reason, last 5 min | `sum by (reason) (increase(saga_compensated_total[5m])) > 0` |
| Firing alerts | `ALERTS{alertstate="firing"}` |

## 8. Known limitations and pending work

* **RabbitMQ is not Ready with the current chart:** its readiness probe (`check_port_connectivity`) tests every port through the pod name, but `15692` only listens on `127.0.0.1` (section 3.3). Adding `--address 127.0.0.1` to the command worked in the cluster of section 6.4. It is not in the chart yet.
* **The histogram bounds of section 3.1 are overridden:** `application.properties` sets the same property a second time, with `100ms,500ms,1s`, and the last one wins. The 500 ms comparison, the p95 alert and the SLOs stay exact, but p50/p95/p99 are less precise and never show more than 1 s.
* **Prometheus keeps no history across restarts:** it has no volume in Kubernetes, so a change to the rules (which restarts it) clears the metrics.
* **Readiness not used by Kubernetes for the business services:** their probes are TCP because of mTLS (section 2). Pending a management port without mTLS in the chart.
* **No Alertmanager:** alerts are visible in Prometheus and Grafana but not sent anywhere.
* **The rule tests do not run in CI yet:** they run with `promtool` (section 6.1).
* **The live verification ran on one machine** with one RabbitMQ node and one instance of `aircraft-service`. The three-node cluster on PC3/PC5 and the Kubernetes chart were checked by configuration only (section 6.5), except for what section 6.4 ran on k3d.

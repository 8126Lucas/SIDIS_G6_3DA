# AISafe Flight Management System — Observability: Distributed Tracing, Centralized Logs and RGPD

WP2, issue #60. Decision and alternatives: [ADR-011](architecture/decisions/ADR-011-loki-jaeger-vs-elk-zipkin.md). Metrics, dashboards and alerts (#61): [observability-metrics-and-alerts.md](observability-metrics-and-alerts.md).

---

## 1. Overview

| Component | Image | Where | Ports | Role |
| :--- | :--- | :--- | :--- | :--- |
| **Jaeger** | `jaegertracing/jaeger:2.13.0` | PC1 (`jaeger`, `jaeger/jaeger-config.yaml`), Helm `tracing.yaml` | `4318` OTLP HTTP (`4317` OTLP gRPC), `16686` UI | Receives the spans of every service; in-memory storage, at most 5 000 traces |
| **Loki** | `grafana/loki:3.6.3` | PC1 (`loki`, volume `loki-data`), Helm `logging.yaml` (StatefulSet, 2Gi PVC) | `3100` (OTLP `/otlp/v1/logs`, query API) | Receives the logs of every service; 7-day retention |
| **Grafana** | `grafana/grafana:11.2.0` | PC1 (`grafana`), Helm `monitoring.yaml` | `3000` | Prometheus, Loki and Jaeger datasources, linked by `trace_id`; dashboards of #61 in the folder SIDIS |

```
gateway, aircraft, airport, flight, maintenance, route
   │  spans  (OTLP HTTP) ── OTLP_TRACING_ENDPOINT = http://<IP_PC1>:4318/v1/traces   ──► Jaeger
   │  logs   (OTLP HTTP) ── OTLP_LOGGING_ENDPOINT = http://<IP_PC1>:3100/otlp/v1/logs ──► Loki
   └─ console: one ECS JSON line per log (LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs) with traceId, spanId, sagaId
                                                                   Grafana ──► Loki ⇄ Jaeger
```

The Eureka nodes are not instrumented: they have no business requests.

## 2. Distributed tracing

* **Library:** Micrometer Tracing with the OpenTelemetry bridge (`micrometer-tracing-bridge-otel`, `opentelemetry-exporter-otlp`).
* **Propagation:** W3C `traceparent` header.
* **Sampling:** `management.tracing.sampling.probability=1.0`.

| Hop | How the trace context travels |
| :--- | :--- |
| Client → gateway → service | Spring Cloud Gateway and Spring MVC observations; the gateway forwards `traceparent` to the service |
| Service → service (REST) | `RestClient` built from Boot's `RestClientBuilderConfigurer` (`GlobalRestClientConfig`), so every call gets the observation customizer |
| Service → service (gRPC) | `ObservationGrpcClientInterceptor` in `EurekaGrpcChannelManager`, `ObservationGrpcServerInterceptor` in `GrpcServerLifecycle` (aircraft and route) |
| Service → RabbitMQ → service | `spring.rabbitmq.template.observation-enabled=true` and `spring.rabbitmq.listener.simple.observation-enabled=true` (and `setObservationEnabled(true)` on the RabbitTemplates built by hand in aircraft and maintenance): the publisher writes `traceparent` in the message headers, the listener continues the trace |

**Noise filtered** (`TracingNoiseFilterConfig` and properties):
* no spans for `/actuator/**` (probes, Prometheus);
* no spans for the Eureka client (`/eureka/`);
* no spans for Spring Security filters (`management.observations.enable.spring.security=false`);
* no spans for `@Scheduled` tasks.

**Volume limits** (`TraceVolumeLimitConfig`, same package): an error that repeats in a loop must not fill Jaeger's memory.
* Every attribute value, including the `exception.stacktrace` of exception events, is cut at **4 096 characters** (OpenTelemetry `SpanLimits`). The message and the first frames stay.
* Each service instance exports at most **100 spans per trace**. The following spans of that trace are dropped, with one `WARN` line (`Trace <id> passou 100 spans nesta instância…`). A normal request stays far below that.
* **Order of the wrappers:** both configurations wrap the `SpanExporter` bean with a BeanPostProcessor that implements `Ordered` (`TelemetryMaskingConfig.ORDER`, then `TraceVolumeLimitConfig.ORDER`). The chain is always limit → masking → OTLP exporter, so spans over the limit are dropped before they are masked, whatever order Spring finds the classes in.
* Why: before the dead-letter queues ([ADR-014](architecture/decisions/ADR-014-rabbitmq-dead-letters.md)), a RabbitMQ event that could not be projected into Redis was redelivered forever. Every redelivery was a new span with a stack trace in the same trace, and Jaeger was killed for lack of memory. Without the limits one trace kept growing; `max_traces` caps the number of traces, not their size. Now a failing delivery is tried twice and then dead-lettered, so the loop ends. The limits stay as a safeguard against any other error that repeats inside one trace.

## 3. Centralized logs

* **Appender:** `OtlpLogExportConfig` installs the OpenTelemetry logback appender on the root logger once the context has started. Every log line, of the application or of a library, is sent to Loki. Each line carries:
  * `trace_id` and `span_id` (structured metadata in Loki);
  * the label `service_name` (from `spring.application.name`);
  * the MDC key **`sagaId`**, when present. It is the only MDC key exported (`EXPORTED_MDC_KEYS`), so other MDC values never leave the service.
* **Access log:** one line per request, written inside the request's span:
  * HTTP: `AccessLogFilter` in the services, `AccessLogWebFilter` in the gateway. Format: `HTTP GET /api/... -> 200 (12 ms)`. It covers 401/403 too and skips `/actuator`.
  * gRPC: `GrpcAccessLogInterceptor`. Format: `gRPC <service>/<method> -> OK (3 ms)`.

  It logs the method, path, status and duration only. The query string, headers and body are never logged.
* **Console:** in Docker Compose and Kubernetes the console is ECS JSON (`LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs`) with the same `traceId`, `spanId` and `sagaId`. Locally and in CI it stays plain text.

### Useful LogQL queries (Grafana → Explore → Loki)

```
{service_name=~".+"} | trace_id="<traceId>"            # every log of one request, all services
{service_name=~".+"} | sagaId="<sagaId>"               # every log of one saga
{service_name="flight-service"} |= "ERROR"             # errors of one service
{service_name=~".+"} |= "-> 5"                          # requests answered with 5xx
```

## 4. RGPD

### 4.1. Masking: credentials never leave the service

`TelemetryMaskingConfig` (package `…tracing` of each of the six instrumented modules) wraps every `SpanExporter` and `LogRecordExporter` bean with a BeanPostProcessor. Whatever creates the span or the log (our code, Spring, a library), it passes through `SensitiveDataMasker` before it is exported.

| Pattern | Example in | Exported as |
| :--- | :--- | :--- |
| JWT (`eyJ….….…`) | `token eyJhbGciOi…` | `token [REDACTED]` |
| `Bearer` / `Basic` credentials | `Authorization: Bearer abc` | `Authorization: Bearer [REDACTED]` |
| `key=value` with `password`, `passwd`, `pwd`, `secret`, `client_secret`, `access_token`, `refresh_token`, `id_token`, `token`, `api_key` | `/token?client_secret=xyz&grant_type=…` | `client_secret=[REDACTED]&grant_type=…` |
| The same keys as JSON fields | `{"password":"x"}` | `{"password":"[REDACTED]"}` |

The JSON row uses the same keys as the `key=value` row (including `pwd` and `api_key`/`apiKey`).

The masker is applied to:
* **Spans:** the string attributes (including arrays), the event attributes (such as exception messages and stack traces) and the status description.
* **Logs:** the body and the string attributes.

The console output is not wrapped, but the code never logs headers, tokens or passwords (checked in #60; see 4.4).

### 4.2. Pseudonymization

* **Only technical identifiers:** logs and spans identify a user only by a technical id, the Keycloak `preferred_username` (`admin`, `planner`, `service-account-<client>`). That is the same value the services use as principal and send as the AMQP header `x-principal`.
* **No personal data:** email addresses, first and last names (also in the Keycloak token) are never read into logs or spans.
* **Where usernames appear:** today no log line contains the username. The access log has no user. It appears only in the databases (event store, Sagas and maintenance records) and in RabbitMQ messages, which are outside the scope of the logs: see [ADR-017](architecture/decisions/ADR-017-rgpd-erasure-and-immutable-events.md).

### 4.3. Retention

| Store | Retention | Where it is set |
| :--- | :--- | :--- |
| Loki | **7 days** (`limits_config.retention_period: 168h`; the compactor deletes older chunks every 10 minutes) | `loki/loki-config.yaml` (Compose) and `deploy/helm/sidis/files/loki-config.yaml` (Kubernetes); keep both files equal |
| Jaeger | Until Jaeger restarts, and at most the last 5 000 traces (in-memory storage, no disk; older traces are dropped first) | `jaeger/jaeger-config.yaml` (Compose) and `deploy/helm/sidis/files/jaeger-config.yaml` (Kubernetes); keep both files equal |
| Console logs | Until the container is removed (Docker) or rotated (Kubernetes) | Docker / kubelet |

### 4.4. How it is tested

* `flight-service` `SensitiveDataMaskingTest`:
  * the masker on each pattern;
  * logs and spans exported through the wrappers carry no JWT, `Bearer`, `Basic`, password or client secret in the body, attributes, events or status;
  * a log whose body is not text (a number, or no body) is exported unchanged;
  * the OTLP exporters created by Spring Boot are the wrapped ones.
* `flight-service` `TraceVolumeLimitTest`: a long stack trace and a long attribute are cut at 4 096 characters; 300 spans of one trace export only 100, and another trace is not affected; the exporter chain built by Spring Boot is limit → masking → OTLP, even when the two configurations are imported in the opposite order.
* `aircraft-service` `ObservabilityHttpTest.credentialsInTheRequestNeverReachJaegerOrLoki` (E2E, CI `java-tests`): sends a JWT in the query string of a real request and checks that neither the trace in Jaeger nor the logs in Loki contain it, and that no span has an `Authorization` header.

## 5. How to diagnose a request

1. **Get a `traceId`.**
   * From a log line: the JSON field `traceId` in `docker logs <container>`.
   * From Grafana: Explore → Loki, `{service_name="APIgateway"} |= "-> 500"`.
   * Or send your own: `traceparent: 00-<32 hex>-<16 hex>-01` in the request (Postman), and use those 32 hex characters.
2. **See the path.** Open `http://<IP_PC1>:16686`, search by trace ID. The waterfall shows each service, the gRPC and RabbitMQ hops and which span failed (red, with the exception as an event).
3. **See the logs.**
   * In Grafana (`http://<IP_PC1>:3000`) → Explore → Loki, run `{service_name=~".+"} | trace_id="<traceId>"`.
   * Or click **Logs for this span** in the Jaeger view inside Grafana.
   * From a log line, the `trace_id` link opens the trace.
4. **For a saga:** search `{service_name=~".+"} | sagaId="<sagaId>"`. It shows the steps and compensations of the participants (route, airport, aircraft), one line per step (`SFO RESERVE_SLOT -> SLOT_REJECTED`). Each line carries the saga's `trace_id`, which opens the whole saga in Jaeger (section 7). The `sagaId` is returned by `POST /api/v3/flights` and by `GET /api/v3/flights/sagas/{sagaId}`.
5. **Nothing in Jaeger or Loki?**
   * Check `OTLP_TRACING_ENDPOINT` and `OTLP_LOGGING_ENDPOINT` in the container (`docker exec <c> env`).
   * Check that `curl http://<IP_PC1>:3100/ready` answers `ready`.
   * Spans and logs are sent in batches, so allow up to about 5 seconds.

## 6. Known limitations

* **Single instances:** Jaeger and Loki run once, on PC1. If PC1 is down, spans and logs are lost; the services keep working.
* **No encryption on OTLP:** OTLP uses plain HTTP, outside mTLS. Credentials are masked before sending, but business data in logs travels unencrypted inside the lab network.
* **Jaeger loses traces on restart** (in-memory storage), and it keeps only the last 5 000 traces.
* **Very long traces are cut:** after 100 spans of one trace in one instance, the rest is not exported (see §2, volume limits). A trace in a redelivery loop shows only its first attempts.
* **Memory:** the OpenTelemetry SDK adds memory to every JVM. The gateway and business containers in `docker-compose.yml` have a 400M limit (300M before #60, when services were already killed for lack of memory).
* **The orchestrator's logs have no `sagaId`:** the flight-service orchestrator does not put the `sagaId` in the MDC (only the participants do), so a search by `sagaId` returns the participants' lines. The flight-service lines of the same saga are found by its `trace_id`.
* **Example traces are from a local run:** the two traces of section 7.2 were recorded on a single machine with the CI setup, not on the five lab PCs.

## 7. Saga traces (SFO)

### 7.1. One trace per saga

The "Schedule Flight Operation" saga (`POST /api/v3/flights`, [ADR-007](architecture/decisions/ADR-007-sfo-orchestrated-saga.md)) is one trace, from the request in the gateway to the last reply:

* **HTTP:** gateway → flight-service, then the REST checks of the route (route-service) and of the aircraft (aircraft-service).
* **AMQP:** every command (`sfo.commands`) and reply (`sfo.replies`) carries `traceparent`, so each step continues the trace: route `route.validate` (T2a), airport `airport.reserve-slot` (T2b, R0 curfew), aircraft `aircraft.reserve` (T3), and the compensations (`airport.release-slot`, flight `REJECTED`).
* **Logs:** the participants log each step inside the saga's MDC (`sagaId`), with the same `trace_id` as the trace.

### 7.2. Example traces for the report

Recorded on 22 Dec 2026 with the CI setup on one machine (profile `test`, all services, Jaeger and Loki).

| Case | `traceId` | `sagaId` | Result | Spans | Services |
| :--- | :--- | :--- | :--- | :---: | :--- |
| Success | `e332516608fd438b846e8742a2348969` | `06a31155-9e65-46e1-be24-6e9fcddcbac4` | `COMPLETED` | 23 | gateway, flight, route, airport, aircraft |
| R0 curfew in T2 (departure 30 min after closing) | `4bc57e17d0fe4052be529809c89af28f` | `db6242e3-fafd-43a0-aaf6-b75cb403e2c0` | `REJECTED` (`CURFEW`) | 19 | gateway, flight, route, airport, aircraft (only the synchronous `GET /api/hangar/aircraft/{registrationNumber}` before the saga; the asynchronous T3 `aircraft-service.sfo.commands` did not run) |

The compensation in the curfew trace:
1. `route-service.sfo.commands receive` → `reply.route.validated send` (T2a passes).
2. `airport-service.sfo.commands receive` → `reply.airport.slot-rejected send` (T2b: departure after closing).
3. `flight-service.sfo.replies receive` → `flight.event.updated send`: the flight is set to `REJECTED`. The failure is before the pivot, and no slot was reserved, so the flight is the only step to compensate.

Jaeger keeps traces in memory only, so both traces are saved in [`observability/traces/`](observability/traces/). To open them: Jaeger UI → **Search** → **JSON File** → choose the file.

### 7.3. How it is tested

`flight-service` `SfoSagaObservabilityHttpTest` (E2E, CI `java-tests`, skipped without `JAEGER_QUERY_URL` and `LOKI_URL`). It creates its own aircraft, because the Bootstrap aircraft are not ready to fly (expired certifications, inactive, in maintenance or in flight). It then picks an active route and a departure inside the hours and the certification of the origin airport.
* `lokiQueryBySagaIdReturnsLogsOfTheThreeParticipants`: a successful SFO; the Loki query by `sagaId` returns logs of route-service, airport-service and aircraft-service.
* `curfewCompensationIsOneTraceInJaeger`: an SFO that departs 30 minutes after closing is `REJECTED` with `CURFEW`. The `trace_id` of its logs in Loki leads to one Jaeger trace with the gateway, flight, route and airport, the slot rejection and the orchestrator receiving it.

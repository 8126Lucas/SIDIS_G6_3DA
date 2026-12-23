# ADR: Jaeger + Loki (OpenTelemetry) instead of ELK and Zipkin

**Date:** December 20, 2026

**Status:** Accepted (implemented in #60; saga traces and the search by `sagaId` verified with the SFO participants of #55)

**Author:** Martim Ferreira (1230850)

**Domain:** all services, docker-compose, Helm chart, CI (WP2, issue #60)

## Context
One request crosses several services: the gateway, the business services (REST and gRPC between them) and RabbitMQ (sync events and the saga commands). Before #60 each container only wrote its own console log. To find out why a request failed, someone had to open the logs of up to twelve containers on five PCs and match them by time.

WP2 asks for:
* distributed tracing with OpenTelemetry, with one trace per request across HTTP, gRPC and AMQP;
* centralized logs that can be searched by `traceId` and by `sagaId`;
* RGPD rules (masking, pseudonymization, retention).

The lab runs on five PCs with Docker Compose (memory limits of 300M per service before #60, 400M after it, see Consequences). A Kubernetes chart is prepared in parallel. The stack must run on PC1 next to HAProxy, Keycloak and Prometheus, and also on a GitHub Actions runner for the end-to-end tests.

## Decision
1. **Instrumentation: OpenTelemetry through Micrometer Tracing** (`micrometer-tracing-bridge-otel`), already part of Spring Boot 3.5.
   * Context is propagated with W3C `traceparent`.
   * Spring's own instrumentation covers HTTP server/client, RestClient, the gateway, RabbitMQ (`observation-enabled`) and gRPC (Micrometer interceptors).
   * No Java agent.
2. **Traces: Jaeger v2** (`jaegertracing/jaeger:2.13.0`).
   * It receives OTLP directly on `4318`.
   * Its UI is on `16686`.
   * Storage is in memory.
3. **Logs: Grafana Loki 3.6** (`grafana/loki:3.6.3`).
   * The services send their logs through the OpenTelemetry logback appender, by OTLP, to `/otlp/v1/logs`.
   * Loki stores `trace_id`, `span_id` and `sagaId` as structured metadata.
   * The console keeps an ECS JSON line with the same fields.
4. **Grafana** links the two:
   * a log line links to its trace in Jaeger;
   * a trace links to all of its logs in Loki.
5. **Sampling at 100%** (`management.tracing.sampling.probability=1.0`), with noise filtered at the source:
   * no spans for `/actuator` or Eureka;
   * no spans for Spring Security filters or `@Scheduled` tasks.
6. **RGPD in the pipeline:** every span and log exporter is wrapped by `TelemetryMaskingConfig`.
   * The wrapper removes JWTs, `Bearer`/`Basic` credentials, passwords and client secrets before anything leaves the service.
   * Retention is 7 days in Loki. Jaeger keeps traces in memory only.
   * Details are in [observability-tracing-and-logs.md](../../observability-tracing-and-logs.md).

### Why 100% sampling
* **Low traffic:** traffic in the lab and in the defence is a few requests per second. Every request costs a handful of spans, which is negligible for Jaeger and Loki.
* **Rare failures are the point:** the traces we need most are of rare failures, such as one compensation, one 500 or one timeout. Sampling at 10% would lose most of them.
* **Link to logs:** a log line whose trace was not sampled has no trace to link to.
* **No collector needed:** tail-based sampling (keep only errors and slow traces) would need an OpenTelemetry Collector in the middle. That is one more component to run on PC1.
* **Easy to change:** a production deployment would lower the probability or add tail sampling, by changing one property and the endpoint. The code stays the same.

## Alternatives considered
- **ELK (Elasticsearch, Logstash/Beats, Kibana): rejected.**
  * Elasticsearch indexes the full text of every log and needs 1–2 GB of heap to be stable. That is more than any single service on a lab PC.
  * It also needs a shipper (Filebeat/Logstash) per PC to read the container logs.
  * Loki only indexes labels (`service_name`) and keeps the text compressed. One 512M container is enough.
  * Loki accepts OTLP natively, so the services push their logs with the `trace_id` already attached and no shipper is needed.
  * Grafana is already the dashboard for Prometheus.
- **Zipkin: rejected.**
  * It works with Micrometer Tracing (Brave or OTel bridge), but it ingests its own format, so the OTLP exporters would need a Zipkin exporter instead.
  * Its UI has no trace comparison and weaker search by tag.
  * Jaeger v2 is built on the OpenTelemetry Collector, receives OTLP as is and has a ready Grafana datasource with trace→logs links.
  * Choosing OTLP everywhere keeps the backend replaceable (Tempo, Elastic APM, a cloud service).
- **Grafana Tempo instead of Jaeger: not chosen.** It integrates even better with Loki, but needs object storage or a local volume and has no UI of its own. The ticket names Jaeger.
- **OpenTelemetry Java agent: rejected.** It instruments more libraries without code, but adds a `-javaagent` to every image and about 50–100 MB of memory per JVM. It also duplicates what Spring Boot's Micrometer instrumentation already does.
- **OpenTelemetry Collector between services and backends: deferred.** It would allow tail sampling, retries and masking in one place. For now the services export directly and mask in the application, which also keeps credentials from ever leaving the JVM.

## Consequences
- **Searchable by trace:** one search by `trace_id` in Grafana shows the logs of every service of a request, and one click opens the trace in Jaeger.
- **Jaeger keeps traces in memory only.** It loses them on restart, and it keeps at most the last 5 000 traces (`jaeger/jaeger-config.yaml`). This is enough for diagnosis and for the report. Keeping traces would need Badger or Elasticsearch storage.
- **Volume limits on the service side (`TraceVolumeLimitConfig`).** Jaeger filled its 512M container and was killed in a test with all 12 containers.
  * Cause: a RabbitMQ event that cannot be projected into Redis is redelivered forever, and every attempt adds a span with a stack trace to the same trace. `max_traces` does not limit the size of one trace.
  * Each instance therefore cuts attribute values at 4 096 characters and exports at most 100 spans per trace.
  * Cost: a trace in such a loop shows only its first attempts. The loop itself is not fixed by #60.
- **More memory per service.** The OpenTelemetry SDK and its export queues add some memory to every JVM.
  * The services already ran at their 300M container limit with `-Xmx256m`, and one was killed on `main` in a test with all 12 containers on one machine.
  * With #60, seven were killed in the same test.
  * The limit of the gateway and business containers in `docker-compose.yml` went to 400M. In Kubernetes the limit was already 512Mi.
- **Not highly available:** Loki and Jaeger are single instances on PC1. If PC1 is down, the services keep working; spans and logs are dropped after the exporter's retries.
- **OTLP is plain HTTP.** It is not covered by mTLS. The masking ensures that no credentials travel on it, but the logs do contain business data.
- **100% sampling grows with load.** If the system is load-tested, lower `management.tracing.sampling.probability` first.
- **sagaId:** the SFO participants (route, airport, aircraft) put the `sagaId` in the MDC, so the saga logs are searchable by `sagaId` and each line links to the saga's single trace. The flight-service orchestrator does not, so its lines are found by `trace_id`. Example traces of a success and of the R0 curfew compensation: [observability-tracing-and-logs.md, section 7](../../observability-tracing-and-logs.md#7-saga-traces-sfo).

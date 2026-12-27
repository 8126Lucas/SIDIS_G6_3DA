# ADR-018: Metrics, health groups, dashboards and alert rules as code (Prometheus + Grafana)

**Date:** December 23, 2026

**Status:** Accepted (implemented in #61; Saga dashboard and compensation alert added on December 27, 2026). Numbered 015 until that day; [ADR-015](ADR-015-retry-backoff-jitter.md) is now only the retry decision.

**Author:** Martim Ferreira (1230850)

**Domain:** all services, docker-compose, Helm chart, RabbitMQ (WP2, issue #61)

## Context
Before #61, Prometheus scraped the Actuator metrics of every instance, but:
* there were no dashboards and no alerts: someone had to write PromQL by hand to see a latency or an error rate;
* `/actuator/health` was one global status, so a Kubernetes probe could not tell "restart me" from "do not send me traffic";
* the HTTP latency had no histogram, so no p95 could be computed;
* the queues of RabbitMQ were not visible at all.

WP2 asks for:
* dashboards per service (request rate, error rate, p50/p95/p99), for the Saga and for the RabbitMQ queues;
* liveness and readiness groups: liveness depends on nothing external, readiness depends on the database and the broker;
* three alerts with fixed thresholds: Saga compensations above 5 % in 5 minutes, a circuit breaker open for more than 1 minute, p95 latency above 500 ms;
* the histogram buckets aligned with the 500 ms, the alert rules versioned, and a runbook.

The same Prometheus and Grafana run in two places: Docker Compose on PC1 (targets from Eureka) and the Helm chart (targets from Kubernetes).

## Decision
1. **Health groups in every service.**
   * Liveness: only `livenessState`.
   * Readiness: `readinessState`, `db` and `rabbit` in the five business services; only `readinessState` in the gateway and in discovery.
   * Probes are turned on outside Kubernetes too, so the same paths work in Compose and in the tests.
2. **Fixed histogram bounds** for `http.server.requests`: `25ms … 400ms, 500ms, 750ms … 5s`, through `management.metrics.distribution.slo`. One bound is exactly 500 ms. Today a second entry of the same property replaces this list (see Consequences).
3. **Dashboards as code.**
   * The JSON files are kept in `deploy/helm/sidis/files/dashboards/`.
   * Grafana loads them through a file provider, with UI changes turned off.
   * Compose mounts the folder and Helm builds a ConfigMap from it.
4. **Alert rules as code, evaluated by Prometheus.**
   * The rules are in `deploy/helm/sidis/files/alerts/sidis.rules.yml`, with `promtool` unit tests next to them.
   * Prometheus evaluates them every 15 s. Grafana shows them read-only.
   * The Saga compensation alert has no `for`: its 5 minutes are the window of the rate. It divides by the finished Sagas, not by the started ones, so Sagas in progress do not change it.
5. **RabbitMQ metrics from the `rabbitmq_prometheus` plugin, over mTLS.**
   * The plugin listens on `15691` and requires the client certificate of Prometheus.
   * Prometheus reads per-queue metrics from `/metrics/detailed` with only the queue families.
6. **One source file for both environments.** Prometheus and Grafana restart in Helm when a rule or a dashboard changes (checksums).

## Alternatives considered
- **`percentiles-histogram=true` (Micrometer's default buckets): rejected.**
  * It creates 66 buckets per series between 1 ms and 30 s (method × uri × status × instance). That is more than five times the series of the 12 fixed bounds.
  * None of its bounds is 500 ms (the closest are 447 ms and 537 ms), so the alert would compare an interpolated value with the threshold.
  * With a bound at 500 ms, "p95 > 500 ms" is exact: it is the same as "less than 95 % of the requests in bucket `le="0.5"`".
- **Percentiles computed in the service (`publishPercentiles`): rejected.** They cannot be aggregated across instances: the p95 of two instances is not the average of their p95. A histogram can be summed first and the quantile taken afterwards.
- **Grafana-managed alerts instead of Prometheus rules: rejected.**
  * They are stored in Grafana's database, and provisioning them as files uses a Grafana-specific format.
  * Prometheus rules are plain YAML, can be unit-tested with `promtool`, and work without Grafana.
- **Alertmanager: deferred.**
  * The ticket asks for the alerts and for each one to fire on purpose. It does not ask for notifications.
  * Adding Alertmanager means one more container on PC1 and a receiver (e-mail or chat) with its own secrets.
  * The rules already carry `severity` labels and a `runbook` annotation, so it can be added without changing them.
- **Prometheus Operator / kube-prometheus-stack: rejected.**
  * It brings CRDs (`ServiceMonitor`, `PrometheusRule`), Alertmanager, node-exporter and kube-state-metrics.
  * That is a lot for the lab cluster, and it would not work in Docker Compose. The plain Deployment in `monitoring.yaml` runs in both, with the same rules file.
- **Redis in readiness: not done.** The ticket names the database and the broker. If Redis is down, only reads fail, while writes and the Saga keep working. Taking the instance out of the load balancing would stop those as well.
- **`prometheus.return_per_object_metrics = true` (all per-object metrics on `/metrics`): rejected.** It also publishes per-channel and per-connection metrics on every scrape. `/metrics/detailed` with `queue_coarse_metrics` and `queue_consumer_count` returns only what the dashboard uses.
- **RabbitMQ metrics in plain HTTP on `15692`: rejected.** Since #59 every internal connection uses mTLS, and Prometheus already has a client certificate.

## Consequences
- **The three dashboards and the three alerts work.** Each alert was fired on purpose against running services: the circuit breaker alert after 80 s, the p95 alert 5 minutes after the latency went up, and the compensation alert about 30 s after the first rejected Sagas. The evidence is in [observability-metrics-and-alerts.md](../../observability-metrics-and-alerts.md), section 6.
- **With few Sagas, one compensation fires the alert** (1 in 10 is 10 %). The requirement sets no minimum number of Sagas, so none was added. The runbook starts by checking how many there were.
- **Business rejections count as compensations.** A flight refused by the curfew counts the same as a timeout. The dashboard separates them by reason.
- **Kubernetes does not use the readiness group of the business services yet.** Their pods are probed by TCP, because the kubelet has no client certificate for mTLS. A management port without mTLS is needed.
- **The circuit breaker alert counts `half_open` as not recovered.** A circuit breaker that recovers and opens again within the minute keeps the alert active. This is wanted: the destination is still failing.
- **The p50/p95/p99 shown are estimates between bounds.** Only the 500 ms comparison is exact.
- **The 12 bounds of Decision 2 are not the ones in use.** Each `application.properties` sets the property again further down, for the SLOs, with `100ms,500ms,1s`, and the last entry wins. The alert and the SLOs stay exact because 500 ms is in both lists, but the percentiles are less precise and never show more than 1 s.
- **The plain RabbitMQ metrics listener still exists** (it cannot be turned off in 3.12), but it is bound to `127.0.0.1`.
- **In Compose the `application` label is the Eureka name in upper case.** In Kubernetes it is the Spring name in lower case. The dashboards take the values from the data, so both work. Dashboards from the two environments cannot be compared by label value.
- **Prometheus `expand-env` does not expand targets.** The RabbitMQ nodes are reached by host name (`extra_hosts` in Compose), and those names are in the RabbitMQ certificate.

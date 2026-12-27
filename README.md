# SIDIS_G6_3DA (AISafeFMS)

Microservices architecture monorepo for the _Sistemas Distribuídos_ (SIDIS) course project.

## Service Ports
| **Service**                    | **HTTP Ports**                                     | **gRPC Ports**  |
|--------------------------------|----------------------------------------------------|-----------------|
| **`haproxy`** (entry point)    | `443` (API), `8404` (stats)                        |                 |
| **`discovery-service`**        | `8761 - 8762`                                      |                 |
| **`APIgateway`**               | `7979 - 7980`                                      |                 |
| **`aircraft-service`**         | `8081 - 8090`                                      | `10081 - 10090` |
| **`airport-service`**          | `8091 - 8100`                                      |                 |
| **`flight-service`**           | `8111 - 8120`                                      |                 |
| **`maintenance-service`**      | `8121 - 8130`                                      |                 |
| **`route-service`**            | `8131 - 8140`                                      | `10131 - 10140` |
| **`postgresql`**               | `5432`                                             |                 |
| **`rabbitmq`**                 | `5671`, `5675`, `5676` (AMQPS), `15672 - 15674` (management), `15691`, `15693`, `15694` (metrics, HTTPS) | |
| **`redis`**                    | `6379 - 6393` (3 nodes per service)                |                 |
| **`keycloak`** (OAuth2 / OIDC) | `8180`                                             |                 |
| **`prometheus`**               | `9090`                                             |                 |
| **`grafana`**                  | `3000`                                             |                 |
| **`jaeger`** (traces)          | `16686` (UI), `4318` (OTLP HTTP)                   | `4317` (OTLP)   |
| **`loki`** (logs)              | `3100`                                             |                 |

Every service runs two instances (first two ports of its range); Keycloak, Prometheus, Grafana, Jaeger and Loki run once, on PC1. Full matrix: [docs/global-network-and-ports.md](docs/global-network-and-ports.md).

With the `mtls` profile (used by every container in `docker-compose.yml`) the gateway and the business services talk over **HTTPS/gRPC with mutual TLS** and connect to RabbitMQ over **AMQPS**; the plain AMQP port `5672` is disabled. Certificates come from the group's private CA: [docs/security-mtls-and-secrets.md](docs/security-mtls-and-secrets.md).

## Database Choices
- `aircraft-service`: PostgreSQL (Write) + Redis (Read)
- `airport-service`: PostgreSQL (Write) + Redis (Read)
- `flight-service`: PostgreSQL (Write) + Redis (Read)
- `route-service`: PostgreSQL (Write) + Redis (Read)
- `maintenance-service`: PostgreSQL (Write) + Redis (Read)

Writes go to PostgreSQL and are projected into Redis through RabbitMQ events (CQRS). Details: [docs/data-architecture-cqrs.md](docs/data-architecture-cqrs.md).

Authentication: **Keycloak** (realm `aisafe`, `keycloak/realm-aisafe.json`) replaced `auth-service` in iteration 3; Keycloak runs in dev mode and re-imports the realm on every start.

## PC Workload Distribution
Taken from the profiles in `docker-compose.yml` (each PC starts its own profile).

| **PC**            | **Services**                                                                                                                                                                        |
|-------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **PC1 (Lucas)**   | `discovery-node1`, `api-gateway-1`, `keycloak`, `haproxy`, `prometheus`, `grafana`, `jaeger`, `loki`, `redis-aircraft-1`, `redis-maintenance-1`                                                                  |
| **PC2 (Lucas)**   | `aircraft-service-1`, `maintenance-service-1`, `redis-aircraft-2`, `redis-maintenance-2`                                                                                            |
| **PC3 (Gustavo)** | `discovery-node2`, `airport-service-1`, `maintenance-service-2`, `rabbitmq-3`, `redis-aircraft-3`, `redis-maintenance-3`                                                            |
| **PC4 (Tiago)**   | `api-gateway-2`, `airport-service-2`, `flight-service-1`, `route-service-1`, `redis-airport-1`, `redis-flight-1`, `redis-route-1`                                                   |
| **PC5 (Martim)**  | `aircraft-service-2`, `flight-service-2`, `route-service-2`, `postgresql-1`, `rabbitmq-1`, `rabbitmq-2`, `redis-airport-2`, `redis-airport-3`, `redis-flight-2`, `redis-flight-3`, `redis-route-2`, `redis-route-3` |

## Instructions
- **Configure each PC:** copy `.env.example` to `.env` (never commit it) and fill in the IPs, Eureka URLs, `PKI_STORE_PASSWORD`, the PostgreSQL and RabbitMQ credentials (`DB_*`, `RABBITMQ_*`), the Keycloak admin account, the five client secrets (same values on PC1 and on the service's PC) and the seed user passwords. No password has a default in the code: a missing variable makes the service fail when it connects.
- **Generate the certificates (once, on one PC):** with the five final IPs in `.env`, run `bash pki/generate-certs.sh`, then copy the `pki/out/` folder to the other four PCs (without `pki/out/ca/ca.key`) and use the same `PKI_STORE_PASSWORD` everywhere. Each PC generating its own certificates creates different CAs and every call between PCs fails. Renewal and rotation: [docs/security-mtls-and-secrets.md](docs/security-mtls-and-secrets.md).
- **Start a PC:** `docker compose --profile pc<n> up -d` (for example `--profile pc1` on PC1). Local images need `./mvnw clean package -DskipTests` first.
- **Access the API:** through HAProxy at https://192.168.137.1 (the gateway's certificate is signed by the private CA: trust `pki/out/ca/ca.crt` or use `-k`; get a token from Keycloak at `http://<IP_PC1>:8180/realms/aisafe/protocol/openid-connect/token` with client `aisafe-web` and send it as `Authorization: Bearer <token>`). Each gateway can also be reached directly on `7979` / `7980`.
- **Keycloak admin console:** `http://<IP_PC1>:8180` (account from `KEYCLOAK_ADMIN_USER`/`KEYCLOAK_ADMIN_PASSWORD`).
- **Access Eureka (Discovery):** `http://<IP_PC1>:8761` or `http://<IP_PC3>:8762`
- **HAProxy dashboard:** http://192.168.137.1:8404/stats
- **Traces and logs (#60):** Jaeger at `http://<IP_PC1>:16686`, Grafana at `http://<IP_PC1>:3000` (account from `GF_SECURITY_USER`/`GF_SECURITY_PASSWORD`; Loki and Jaeger are already configured). Search the logs of one request with `{service_name=~".+"} | trace_id="<traceId>"`, and the logs of one SFO saga with `{service_name=~".+"} | sagaId="<sagaId>"` (each saga is one trace; example traces of a success and of a curfew compensation in [docs/observability/traces/](docs/observability/traces/)). Tokens and passwords are masked before they leave the services, and Loki keeps logs for 7 days: [docs/observability-tracing-and-logs.md](docs/observability-tracing-and-logs.md).
- **Metrics, dashboards and alerts (#61):** Prometheus at `http://<IP_PC1>:9090` (rules under **Alerts**), Grafana folder **SIDIS** with the dashboards *Serviços (HTTP)* (request rate, errors, p50/p95/p99 per service), *RabbitMQ (filas)* (queue depth, DLQs) and *Sagas (SFO)* (started, completed, compensated by reason, duration). Alerts: p95 above 500 ms for 5 minutes, circuit breaker not closed for 1 minute, more than 5 % of the Sagas compensated in 5 minutes. Health: `/actuator/health/liveness` and `/actuator/health/readiness` on every service. Runbook and evidence: [docs/observability-metrics-and-alerts.md](docs/observability-metrics-and-alerts.md).
- **Run on one machine (as CI does):** start PostgreSQL (with the five `*_db` databases), RabbitMQ, one Redis per service and Keycloak (`keycloak/realm-aisafe.json`, port `8180`, the variables of `.env.example`), then run each jar with `-Dspring.profiles.active=test` (discovery with `test,node1`). See [docs/ci-cd-pipelines.md](docs/ci-cd-pipelines.md).
- **Kubernetes (k3d + Helm):** chart in `deploy/helm/sidis`, with Prometheus, Grafana, Jaeger and Loki included: [deploy/README.md](deploy/README.md).
- **Failure experiments (#62):** with the Kubernetes deployment running, `./run-all.sh --failures` in `deploy/helm/sidis/tests` stops an `aircraft-service` pod and restarts RabbitMQ with Sagas in progress, and checks that every Saga ends without duplicates. Results and evidence: [docs/failure-experiments.md](docs/failure-experiments.md).
- **Quality evaluation (#62):** reliability, compatibility, security and performance against ISO/IEC 25010, with measured scenarios: [docs/quality-evaluation-iso25010.md](docs/quality-evaluation-iso25010.md).
- **Postman:** collections and environments in [docs/postman](docs/postman/README.md).
- **Architecture decisions:** [docs/adr](docs/adr/README.md) (index with authors, and template). Personal data and erasure requests (RGPD): [ADR-017](docs/architecture/decisions/ADR-017-rgpd-erasure-and-immutable-events.md).
- **Documentation:** [docs/README.md](docs/README.md) (global) and `docs/` inside each service.

> **Startup Note:** It is expected to see `Connection Refused` errors in the logs during the first 30-60 seconds. Wait until all services appear in the Eureka dashboard before issuing HTTP requests; the gateway can still answer `503` for about 30 seconds after a service registers, until its registry cache refreshes.

## Default Users
Seed users of the Keycloak realm `aisafe`; each password comes from `AISAFE_<USER>_PASSWORD` in `.env`.

| **Username** | **Role** | **Access** |
|--------------|----------|------------|
| `admin` | `ADMIN` | every endpoint (was `BACKOFFICE`) |
| `planner` | `FLIGHT_PLANNER` | aircraft, airports, routes, flights (was `ATCC`) |
| `engineer` | `MAINTENANCE_ENGINEER` | maintenance (was `MAINTENANCE_TECHNICIAN` / `MAINTENANCE_SUPERVISOR`) |
| `auditor` | `AUDITOR` | read-only, every `GET` |

Role × endpoint: [docs/security-access-matrix.md](docs/security-access-matrix.md).

## CI/CD Architecture
This repository implements automated workflows via GitHub Actions:
- **CI (`ci.yml`):** Scans every commit for secrets with **gitleaks** (`secret-scan`, rules in `.gitleaks.toml`), compiles all modules, then starts the whole system on the runner (Spring profile `test`, with PostgreSQL, RabbitMQ and Redis as service containers a Keycloak container with the `aisafe` realm, and Jaeger and Loki for the observability test) and runs the Java E2E tests (`./mvnw verify`) and the Postman collection (`SIDIS HTTP Tests`) with Newman. A separate job (`mtls-tests`) generates a throwaway CA, starts a TLS-only RabbitMQ and runs the `Mtls*Test` tests of the five services.
- **CD (`cd.yml`):** Triggers on CI success, builds individual Docker images via a matrix strategy, and pushes them to the GitHub Container Registry (GHCR).

*Note: The `docker-compose.yml` adopts a hybrid approach, capable of pulling from GHCR while falling back to local builds if registry credentials are not present.*

## Known Limitations
- **Keycloak in dev mode:** single instance, embedded store, HTTP; changes made in the admin console are lost on restart.
- **Plain-text traffic left:** Eureka, Keycloak, PostgreSQL, Redis, the RabbitMQ management UI and the HAProxy stats page are not encrypted; mTLS covers REST, gRPC, AMQP and the Prometheus scrape (services and RabbitMQ metrics). Spans and logs also go to Jaeger and Loki over plain HTTP (credentials masked).
- **Observability:** Jaeger and Loki run once on PC1; Jaeger keeps the last 5 000 traces in memory (lost on restart). Each service instance exports at most 100 spans per trace and cuts stack traces at 4 096 characters, so a trace stuck in a redelivery loop shows only its first attempts. The SFO participants include `sagaId` in their logs so you can follow a Saga across services in Loki.
- **Metrics and alerts:** no Alertmanager, so alerts show in Prometheus and Grafana but are not sent anywhere. In Kubernetes the business services are probed by TCP (mTLS), so their readiness group is not used yet. The RabbitMQ readiness probe of the chart does not pass yet, and the histogram bounds are overridden by a second definition: [details](docs/observability-metrics-and-alerts.md#8-known-limitations-and-pending-work).
- **Failures in Kubernetes:** a RabbitMQ outage longer than about a minute rejects Sagas and can leave slots booked for rejected flights. The gateway has no timeout and can lose requests when it scales down: [measured results](docs/failure-experiments.md#6-problems-found).
- **Flight data:** `GET /api/flights` has no pagination and misses the latency SLO with many flights (measured with 1836). `GET /api/hangar/analytics/fuel-efficiency` answers `500`, because `flight-service` does not send the `range` it needs: [quality evaluation](docs/quality-evaluation-iso25010.md).
- **RGPD:** the erasure procedure is manual, and there is no retention period yet for events, Sagas and maintenance records: [ADR-017](docs/architecture/decisions/ADR-017-rgpd-erasure-and-immutable-events.md).
- **Certificates:** renewed by hand every year, no revocation; the PC IPs are in the certificates, so an IP change needs new certificates. In Kubernetes the services register in Eureka by Service name, which is in the certificates.
- **Old secrets in the Git history:** removed from the code in #59 but not from old commits; never reuse those values.
- **Projection errors** can leave Redis stale. Inspect the [dead-letter queue](docs/architecture/decisions/ADR-014-rabbitmq-dead-letters.md) after listener retries run out.
- **Clustering:** the Redis containers are not started in cluster mode and the three RabbitMQ nodes are independent brokers.

Full list per service in each `docs/README.md`, and globally in [docs/data-architecture-cqrs.md](docs/data-architecture-cqrs.md) (section 7) and [docs/global-network-and-ports.md](docs/global-network-and-ports.md) (section 7).

## Project Structure
```bash
SIDIS_G6_3DA/
├── .github/
│   ├── workflows/
│   │   ├── cd.yml
│   │   └── ci.yml
│   └── CODEOWNERS
├── aircraft-service/
│   ├── docs/
│   ├── src/
│   │   ├── main/
│   │   └── test/
│   ├── Dockerfile
│   └── pom.xml
├── airport-service/
├── APIgateway/
├── discovery-service/
├── flight-service/
├── maintenance-service/
├── route-service/
├── data/                  # volumes mounted by docker-compose (not tracked)
├── deploy/
│   └── helm/sidis/        # Kubernetes Helm chart (guide in deploy/docs/deployment.md)
│       ├── files/         # dashboards/ (Grafana JSON) and alerts/ (Prometheus rules + promtool tests), also used by docker-compose
│       └── tests/         # deployment tests and failure experiments (run-all.sh)
├── pki/
│   ├── generate-certs.sh  # private CA + one certificate per component (output in pki/out/, not tracked)
│   └── out/               # generated locally, never committed
├── rabbitmq/
│   └── 20-tls.conf        # RabbitMQ: AMQPS only, client certificate required; metrics over HTTPS (mTLS) on 15691
├── jaeger/
│   └── jaeger-config.yaml # Jaeger: OTLP in, in-memory storage capped at 5 000 traces
├── loki/
│   └── loki-config.yaml   # Loki: OTLP logs, 7-day retention
├── grafana/
│   └── provisioning/      # Grafana datasources (Prometheus, Loki, Jaeger) and dashboard provider
├── keycloak/
│   └── realm-aisafe.json  # realm, roles, clients and seed users (secrets as ${ENV} placeholders)
├── docs/
│   ├── postman/
│   └── ...                # global documentation and diagrams
├── .env                   # local only (see .env.example)
├── .env.example
├── .gitignore
├── .gitleaks.toml         # gitleaks rules (CI secret scan)
├── .gitleaksignore        # historical findings already removed
├── docker-compose.yml
├── haproxy.cfg
├── postgres-init.sql
├── prometheus.yml
├── LICENSE
├── mvnw / mvnw.cmd
├── pom.xml
└── README.md
```

## Colaborators
- Lucas Santos
- Gustavo Abrantes
- Martim Ferreira
- Tiago Silva

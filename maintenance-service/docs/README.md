# Maintenance Service (`maintenance-service`) — Technical Documentation

This folder documents the behavior that is currently implemented in code for the `maintenance-service` microservice.

---

## 1. Scope and Responsibilities

The service is a Spring Boot microservice focused on aircraft maintenance templates, maintenance records, and maintenance reporting.

Current implemented responsibilities:

* Register maintenance templates (type, component attribute, expected duration, checklist) (US115).
* Register maintenance records for an aircraft from a template, after checking the aircraft in `aircraft-service` (US116).
* Query templates (US117) and records, move a record to `ONGOING` and complete it (US119).
* Change the component attribute of a record (US217) and search records by aircraft, attribute and date range (US218).
* Report ongoing maintenance (US219), maintenance costs per aircraft or model (US220), and average turnaround time per aircraft model (US221).
* Raise maintenance alerts by calendar days or flight hours (US222).
* Summarize used parts and raise low-stock alerts (US226).
* Validate the Keycloak JWT of every request (OAuth2 resource server) and authorise each endpoint by realm role.
* Return standardized API errors via `GlobalExceptionHandler`.

Important implementation notes:

* **CQRS (iteration 2).** Commands write to PostgreSQL (`maintenance_db`) and publish an event to RabbitMQ; a listener in the service projects it into the Redis cluster. Template reads, record searches, reports and alerts read from Redis; `GET /records/{id}` still reads PostgreSQL. Details: [`../../docs/data-architecture-cqrs.md`](../../docs/data-architecture-cqrs.md).
* The read models have `@Indexed` fields, so template lookups by id and status-based reports work on Redis.
* `Bootstrap` seeds PostgreSQL when it is empty and then, on **every** start, republishes every template and record, so Redis is rebuilt from PostgreSQL.
* **Known gaps (checked by running commit `5240749`):**
  * **No protection against failing projections.** The listeners have no error handling or dead-letter queue, so an event that cannot be projected is redelivered forever (see `../../docs/data-architecture-cqrs.md`, section 7). `PATCH /records/{id}` now rejects a null attribute (`400`), which was the known way to cause this.
* Creating a template or a record answers `201 Created` with the created template or record in the body.
* **Security (WP4, #58).** `MaintenanceSecurityConfig` makes the service an OAuth2 resource server (Keycloak JWT: signature, issuer, expiry, `aud` = `maintenance-service`) and enforces the `@PreAuthorize` roles (section 2.1); calls to `aircraft-service` carry this service's own Keycloak token, so alerts and record creation work for every allowed role (before, the forwarded user token made alerts empty for everyone but `ATCC` and record creation fail for `ADMIN`).
* `GET /api/maintenance/reports/hours` (iteration 2, `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR`) returns the total maintenance hours per aircraft, from the `MaintenanceHoursReport` read model.
* There is optimistic locking on `MaintenanceRecord` via `@Version` (not on `MaintenanceTemplate`); conflicts map to `409`.
* Records are completed through `PATCH /api/maintenance/records/{id}/complete`; `updateProgress(...)` (duration and used parts) is still not exposed.
* `DomainException` now maps to `404 Not Found`, so every business-rule rejection (for example an invalid status transition) is also reported as `404`.
* Outgoing calls have 2-second timeouts and up to 3 attempts (`@Retryable`, enabled with `@EnableRetry`).
* A template that is not found locally is looked up in other instances through `PeerForwarder`, but the service id passed is `aircraft-service` (see `domain-and-resilience.md`, section 6).

---

## 2. Runtime and Configuration

| Resource / Parameter | Current Value | Description |
| :--- | :--- | :--- |
| Service Port | `8121` (instance 1, PC2), `8122` (instance 2, PC3) | `server.port`, overridden by `SERVER_PORT` in `docker-compose.yml` |
| API Prefix | `/api/maintenance` | Base mapping in `MaintenanceRecordController` |
| Write database | PostgreSQL `jdbc:postgresql://${IP_PC5}:5432/maintenance_db` | User and password from `DB_USERNAME` / `DB_PASSWORD` (no default) |
| Schema Strategy | `update` | `spring.jpa.hibernate.ddl-auto` |
| Read database | Redis cluster `${SPRING_REDIS_CLUSTER_NODES}` (profile `docker`) | Default `localhost:6382,6383,6384`; in the lab `redis-maintenance-1..3`; hashes `MaintenanceRecord`, `MaintenanceTemplate`. Without the `docker` profile: standalone Redis on `localhost:6379` (`6382` with the `test` profile) |
| Profiles | `docker,mtls` (set in `docker-compose.yml`), `test` (CI) | `application-mtls.properties`: HTTPS with client certificate, mTLS clients, AMQPS. `application-docker.properties`: Redis cluster. `application-test.properties`: PostgreSQL, Eureka, RabbitMQ and Redis on `localhost` |
| Message broker | RabbitMQ `${IP_PC5}:5672,${IP_PC5}:5673,${IP_PC3}:5674` (plain AMQP, without `mtls`); with `mtls`: `${IP_PC5}:5671,${IP_PC5}:5675,${IP_PC3}:5676` over AMQPS | User from `RABBITMQ_USERNAME` / `RABBITMQ_PASSWORD` (no default); Exchanges `maintenance.exchange`, `maintenancetemplate.exchange` |
| Metrics | `/actuator/prometheus`, `/actuator/health` | Scraped by Prometheus; public (no token) |
| OpenAPI Docs | `/api/docs` | springdoc API docs path |
| Swagger UI | `/api/swagger-ui` | springdoc Swagger UI path |
| Service Registry | `${EUREKA_URL_1},${EUREKA_URL_2}` | Both discovery nodes; registers with `${IP_PC<n>}` as its address |
| Outgoing Call Timeouts | `2000` ms connect / `2000` ms read | `GlobalRestClientConfig` |
| mTLS (profile `mtls`) | SSL bundle `internal`: `PKI_KEYSTORE_LOCATION` (default `file:/pki/keystore.p12`), `PKI_TRUSTSTORE_LOCATION` (default `file:/pki/truststore.p12`), `PKI_STORE_PASSWORD` | `server.ssl.client-auth=need`; the load-balanced `RestClient` presents the service certificate; gRPC client to `aircraft-service` (TLS with the service certificate); registers in Eureka as secure (`https`). Certificates from `pki/generate-certs.sh`, see [`docs/security-mtls-and-secrets.md`](../../docs/security-mtls-and-secrets.md) |
| Tracing and logs (#60) | `OTLP_TRACING_ENDPOINT` (default `http://localhost:4318/v1/traces`), `OTLP_LOGGING_ENDPOINT` (default `http://localhost:3100/otlp/v1/logs`), `management.tracing.sampling.probability=1.0` | Spans to Jaeger and logs to Loki over OTLP HTTP, in one trace with the gateway and the other services: HTTP server, `RestClient`, RabbitMQ publish and listen; gRPC client to `aircraft-service` (`ObservationGrpcClientInterceptor`). `AccessLogFilter` writes one line per request (method, path without query, status, ms); logs carry `trace_id`, `span_id` and the MDC key `sagaId`. `TelemetryMaskingConfig` masks JWTs, `Bearer`/`Basic` credentials, passwords and secrets before export (RGPD). `TraceVolumeLimitConfig` cuts attribute values (stack traces) at 4 096 characters and exports at most 100 spans per trace per instance, so a redelivery loop cannot fill Jaeger. Package `com.sidis.maintenanceservice.infrastructure.tracing`; see [`docs/observability-tracing-and-logs.md`](../../docs/observability-tracing-and-logs.md) |
| Token issuer / JWKS | `aisafe.security.issuer-uri` ← `KEYCLOAK_ISSUER_URI`, `aisafe.security.jwk-set-uri` | Default `http://localhost:8180/realms/aisafe`; Docker `http://${IP_PC1}:8180/realms/aisafe` |
| Audience | `aisafe.security.audience=maintenance-service` | Tokens without it in `aud` get `401` |
| Client Credentials | `aisafe.security.client-id=maintenance-service`, `client-secret` ← `MAINTENANCE_SERVICE_CLIENT_SECRET` | Token endpoint `aisafe.security.token-uri` (default `<issuer>/protocol/openid-connect/token`) |

### 2.1. Roles per Endpoint (enforced)

| Endpoint | `@PreAuthorize` roles |
| :--- | :--- |
| `POST /templates` | `MAINTENANCE_ENGINEER`, `ADMIN` |
| `GET /templates/{id}` | `MAINTENANCE_ENGINEER`, `ADMIN`, `AUDITOR` |
| `GET /templates` | any valid token |
| `POST /record` | `MAINTENANCE_ENGINEER`, `ADMIN` |
| `GET /records/{id}` | `MAINTENANCE_ENGINEER`, `ADMIN`, `AUDITOR` |
| `PATCH /records/{id}/status` | `MAINTENANCE_ENGINEER`, `ADMIN` |
| `GET /turnaround-average` | `MAINTENANCE_ENGINEER`, `ADMIN`, `AUDITOR` |
| `GET /ongoing` | `MAINTENANCE_ENGINEER`, `ADMIN`, `AUDITOR` |
| `GET /reports/costs` | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR` |
| `GET /alerts` | `FLIGHT_PLANNER`, `MAINTENANCE_ENGINEER`, `ADMIN`, `AUDITOR` |
| `PATCH /records/{id}` | `MAINTENANCE_ENGINEER`, `ADMIN` |
| `PATCH /records/{id}/complete` | `MAINTENANCE_ENGINEER`, `ADMIN` |
| `GET /reports/hours` | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR` |
| `GET /records` | any valid token |
| `GET /parts/inventory` | `MAINTENANCE_ENGINEER`, `ADMIN`, `AUDITOR` |
| `GET /parts/low-stock` | `MAINTENANCE_ENGINEER`, `ADMIN`, `AUDITOR` |

`ADMIN` is on every endpoint and `AUDITOR` on every `GET` with a role rule. `SERVICE` marks the endpoints other services call with their service token. A missing or invalid token gets `401`, a role not listed gets `403`. Full matrix: [`../../docs/security-access-matrix.md`](../../docs/security-access-matrix.md).

External client base URLs configured in code (resolved through Eureka via `@LoadBalanced` `RestClient.Builder`):

* `aircraft-service`: `http://aircraft-service`

All outgoing calls go through `ServiceTokenInterceptor`, which adds this service's Keycloak service token (Client Credentials, `ServiceTokenProvider`; see [`ADR-006`](../../docs/architecture/decisions/ADR-006-user-token-vs-service-token.md)). `PeerForwarder` keeps the user's token.

API Gateway routing (clients call HAProxy at `https://192.168.137.1`, which forwards to one of the two gateways):

* `/api/maintenance/**` is routed to `lb://maintenance-service` after the gateway validates the Keycloak JWT; the `Authorization` header is forwarded unchanged.
* `/api/welcome` is not under `/api/maintenance`, so it is only reachable directly on the service port.

---

## 3. Documentation Index

This `docs/` directory is organized as follows:

* `api-specification.md`: Real API contract implemented by the controller and services.
* `domain-and-resilience.md`: Domain model, lifecycle rules, integrations, exception mapping, concurrency, and security notes.
* `architecture/architecture-c4-level3.md`: Component-level architecture aligned with current classes.
* `architecture/architecture-c4-level3.puml`: PlantUML source of the architecture diagram.
* `sequence-diagrams/README.md`: Dynamic behavior narrative for read, write, and inter-service flows.
* `sequence-diagrams/scenario-1-query-maintenance.puml`: Sequence for template and record queries.
* `sequence-diagrams/scenario-2-register-maintenance.puml`: Sequence for template and record registration and status change.
* `sequence-diagrams/scenario-3-maintenance-reports.puml`: Sequence for reports and alerts that depend on `aircraft-service`.
* [`../../docs/data-architecture-cqrs.md`](../../docs/data-architecture-cqrs.md): global description of the CQRS split, the RabbitMQ events and the Redis cluster.

---

## 4. Quick Start

The service needs PostgreSQL, a Redis cluster and RabbitMQ (see section 2). In the lab the instances run on PC2 and PC3:

```bash
docker compose --profile pc2 up -d    # maintenance-service-1 (8121)
docker compose --profile pc3 up -d    # maintenance-service-2 (8122)
```

Call the API through HAProxy (requires a token from Keycloak, realm `aisafe`, client `aisafe-web`):

```bash
curl -k -H "Authorization: Bearer <token>" https://192.168.137.1/api/maintenance/templates
```

Calling the service port directly: with the `mtls` profile (Docker) only `https://<IP_PC2>:8121/api/...` with a client certificate of the group's CA is accepted (no certificate: TLS handshake refused; plain `http://`: `400`), and then without a valid token it returns `401`; with both it behaves as through the gateway. Without `mtls` (`test` profile) the port is plain `http://` and only the token is checked.

Inspect the read model: `redis-cli -c -p 6382 KEYS 'MaintenanceTemplate*'`. Inspect the queues: RabbitMQ management on `http://<IP_PC5>:15672` (account from `RABBITMQ_USERNAME` / `RABBITMQ_PASSWORD`; the management UI is plain HTTP).

Open Swagger UI:

* URL: `http://<IP_PC2>:8121/api/swagger-ui`
* The UI page loads, but the OpenAPI document at `/api/docs` is not in the filter's exemption list (it only exempts paths containing `/api-docs`), so the spec request returns `403`.

The `.http` files under `src/test/java` still call the old `https://localhost:7979/auth/login` route, which no longer exists. Files that had a pasted JWT now use the placeholder `COLAR_AQUI_UM_ACCESS_TOKEN_DO_KEYCLOAK` (real tokens were removed from Git in #59): replace it with a token obtained from Keycloak.

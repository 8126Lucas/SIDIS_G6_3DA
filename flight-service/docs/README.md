# Flight Operations Service (`flight-service`) — Technical Documentation

This folder documents the behavior that is currently implemented in code for the `flight-service` microservice.

---

## 1. Scope and Responsibilities

The service is a Spring Boot microservice focused on flight scheduling and route-based reporting.

Current implemented responsibilities:

* Schedule a flight after synchronous checks against `aircraft-service`, `route-service` and `airport-service` (US212).
* List all flights and the flights of one aircraft (US213).
* Produce a route utilization report with the number of flights per route (US229).
* Increment the route usage counter in `route-service` each time a flight is scheduled.
* Validate the Keycloak JWT of every request (OAuth2 resource server) and authorise each endpoint by realm role.
* Return standardized API errors via `GlobalExceptionHandler`.

Important implementation notes:

* **CQRS (iteration 2).** Commands write to PostgreSQL (`flight_db`); after the transaction commits, a `FlightEventPublisher` sends a `FlightChangedEvent` (the whole read model, with its JPA `@Version`) to `flight.exchange`, and `FlightRedisProjector` stores it in Redis unless Redis already has the same or a newer version. Reads go through `FlightQueryService` and Redis. On every start, `Bootstrap` republishes every row, so Redis is rebuilt from PostgreSQL. Details: [`../../docs/data-architecture-cqrs.md`](../../docs/data-architecture-cqrs.md).
* **Security (WP4, #58).** `FlightSecurityConfig` makes the service an OAuth2 resource server: `JwtDecoderConfig` checks signature (Keycloak JWKS), issuer, expiry and that `aud` contains `flight-service`; `KeycloakJwtConverter` maps the realm roles; `@PreAuthorize` is enforced (`@EnableMethodSecurity`) and a denied role answers `403` (section 2.1).
* Downstream `4xx` answers from `route-service` (lookup and usage `PATCH`) are now turned into `DomainException` → `409`.
* There is optimistic locking on `Flight` via `@Version`; conflicts map to `409`.
* Every request (except `/actuator/health`, `/actuator/info`, `/actuator/prometheus` and the OpenAPI paths) needs a valid token, otherwise `401`, also when port `8111` is called directly (see `domain-and-resilience.md`, section 6).
* Outgoing calls carry the service's own Keycloak token (Client Credentials, client `flight-service`) and published RabbitMQ messages carry the user in `x-principal` (Saga hook).
* The synchronous endpoint creates a `SCHEDULED` flight. `POST /api/v3/flights` starts the SFO Saga with a `PENDING` flight that becomes `SCHEDULED` or `REJECTED`. See [SFO metrics and PromQL](../../docs/wp1-sagas.md#sfo-metrics).
* The utilization report counts flights per route; it does not sum flight hours.
* Outgoing calls have 900 ms connect and read timeouts. Resilience4j retries a read once on a transient failure. Route updates use a single `PATCH` attempt.
* There is no `maintenance-service` integration.

---

## 2. Runtime and Configuration

| Resource / Parameter | Current Value | Description |
| :--- | :--- | :--- |
| Service Port | `8111` (instance 1, PC4), `8112` (instance 2, PC5) | `server.port`, overridden by `SERVER_PORT` in `docker-compose.yml` |
| API Prefix | `/api/flights` | Base mapping in `FlightController` |
| Write database | PostgreSQL `jdbc:postgresql://${IP_PC5}:5432/flight_db` | User and password from `DB_USERNAME` / `DB_PASSWORD` (no default); tables created by Hibernate (`ddl-auto=update`) |
| Read database | Redis cluster `${SPRING_REDIS_CLUSTER_NODES}` (profile `docker`) | Default `localhost:6388,localhost:6389,localhost:6390`; in the lab `redis-flight-1..3`; hash `Flight`. Without the `docker` profile: standalone Redis on `localhost:6379` (`6388` with the `test` profile) |
| Message broker | RabbitMQ `${IP_PC5}:5672,${IP_PC5}:5673,${IP_PC3}:5674` (plain AMQP, without `mtls`); with `mtls`: `${IP_PC5}:5671,${IP_PC5}:5675,${IP_PC3}:5676` over AMQPS | User from `RABBITMQ_USERNAME` / `RABBITMQ_PASSWORD` (no default); Overridden by `SPRING_RABBITMQ_ADDRESSES` in `docker-compose.yml`; exchange `flight.exchange` |
| Profiles | `docker,mtls` (set in `docker-compose.yml`), `test` (CI) | `application-mtls.properties`: HTTPS with client certificate, mTLS clients, AMQPS. `application-docker.properties`: Redis cluster. `application-test.properties`: PostgreSQL, Eureka, RabbitMQ and Redis on `localhost` |
| Metrics | `/actuator/prometheus`, `/actuator/health` | Scraped by Prometheus; public (no token) |
| Schema Strategy | `update` | `spring.jpa.hibernate.ddl-auto` |
| Service Registry | `${EUREKA_URL_1},${EUREKA_URL_2}` | Both discovery nodes (`prefer-ip-address=true`); registers with `${IP_PC<n>}` as its address |
| Token issuer / JWKS | `aisafe.security.issuer-uri` ← `KEYCLOAK_ISSUER_URI`, `aisafe.security.jwk-set-uri` | Default `http://localhost:8180/realms/aisafe`; Docker `http://${IP_PC1}:8180/realms/aisafe` |
| Audience | `aisafe.security.audience=flight-service` | Tokens without it in `aud` get `401` |
| Client Credentials | `aisafe.security.client-id=flight-service`, `client-secret` ← `FLIGHT_SERVICE_CLIENT_SECRET` | Token endpoint `aisafe.security.token-uri` (default `<issuer>/protocol/openid-connect/token`) |
| Outgoing Call Timeouts | `900` ms connect / `900` ms read | `GlobalRestClientConfig` |
| mTLS (profile `mtls`) | SSL bundle `internal`: `PKI_KEYSTORE_LOCATION` (default `file:/pki/keystore.p12`), `PKI_TRUSTSTORE_LOCATION` (default `file:/pki/truststore.p12`), `PKI_STORE_PASSWORD` | `server.ssl.client-auth=need`; the load-balanced `RestClient` presents the service certificate; registers in Eureka as secure (`https`). Certificates from `pki/generate-certs.sh`, see [`docs/security-mtls-and-secrets.md`](../../docs/security-mtls-and-secrets.md) |
| Tracing and logs (#60) | `OTLP_TRACING_ENDPOINT` (default `http://localhost:4318/v1/traces`), `OTLP_LOGGING_ENDPOINT` (default `http://localhost:3100/otlp/v1/logs`), `management.tracing.sampling.probability=1.0` | Spans to Jaeger and logs to Loki over OTLP HTTP, in one trace with the gateway and the other services: HTTP server, `RestClient`, RabbitMQ publish and listen. `AccessLogFilter` writes one line per request (method, path without query, status, ms); logs carry `trace_id`, `span_id` and the MDC key `sagaId`. `TelemetryMaskingConfig` masks JWTs, `Bearer`/`Basic` credentials, passwords and secrets before export (RGPD). `TraceVolumeLimitConfig` cuts attribute values (stack traces) at 4 096 characters and exports at most 100 spans per trace per instance, so a redelivery loop cannot fill Jaeger. Package `com.sidis.flightservice.infrastructure.tracing`; see [`docs/observability-tracing-and-logs.md`](../../docs/observability-tracing-and-logs.md) |

### 2.1. Roles per Endpoint (enforced)

| Endpoint | `@PreAuthorize` roles | User story (comment in code) |
| :--- | :--- | :--- |
| `POST /api/flights/scheduled` | `FLIGHT_PLANNER`, `ADMIN` | US212 |
| `GET /api/flights/aircraft/{registrationNumber}` | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR`, `SERVICE` | US213 |
| `GET /api/flights/reports/route-utilization` | `ADMIN`, `AUDITOR` | US229 |
| `GET /api/flights` | any valid token | — |

`aircraft-service` calls `GET /api/flights` and `GET /api/flights/aircraft/{reg}` with its service token (role `SERVICE`). Full matrix: [`../../docs/security-access-matrix.md`](../../docs/security-access-matrix.md).

External client base URLs configured in code (resolved through Eureka via the shared `@LoadBalanced` `RestClient.Builder`):

* `aircraft-service`: `http://aircraft-service`
* `route-service`: `http://route-service`
* `airport-service`: `http://airport-service`

All outgoing calls go through `ServiceTokenInterceptor`, which adds the `flight-service` service token from `ServiceTokenProvider` (Client Credentials, cached until it expires; see [`ADR-006`](../../docs/architecture/decisions/ADR-006-user-token-vs-service-token.md)). `PeerForwarder` keeps the user's token.

API Gateway routing (clients call HAProxy at `https://192.168.137.1`, which forwards to one of the two gateways):

* `/api/flights/**` is routed to `lb://flight-service` after the gateway validates the Keycloak JWT; the `Authorization` header is forwarded unchanged.

---

## 3. Documentation Index

This `docs/` directory is organized as follows:

* `api-specification.md`: Real API contract implemented by the controller and services.
* `domain-and-resilience.md`: Domain model, scheduling rules, integrations, exception mapping, concurrency, and security notes.
* `architecture/architecture-c4-level3.md`: Component-level architecture aligned with current classes.
* `architecture/architecture-c4-level3.puml`: PlantUML source of the architecture diagram.
* `sequence-diagrams/README.md`: Dynamic behavior narrative for read and write flows.
* `sequence-diagrams/scenario-1-query-flights.puml`: Sequence for read/report flows.
* `sequence-diagrams/scenario-2-schedule-flight.puml`: Sequence for the scheduling flow.

---

## 4. Quick Start

Run locally:

```bash
./mvnw spring-boot:run
```

Call the API through the gateway (requires a token from Keycloak, realm `aisafe`, client `aisafe-web`):

```bash
curl -k -H "Authorization: Bearer <token>" https://192.168.137.1/api/flights
```

Calling the service port directly: with the `mtls` profile (Docker) only `https://localhost:8111/api/...` with a client certificate of the group's CA is accepted (no certificate: TLS handshake refused; plain `http://`: `400`), and then without a valid token it returns `401`; with both it behaves as through the gateway. Without `mtls` (`test` profile) the port is plain `http://` and only the token is checked.


There is no Swagger UI: `springdoc-openapi` is not a dependency of this service. `application.properties` now sets `springdoc.api-docs.path=/api/docs` and `springdoc.swagger-ui.path=/api/swagger-ui`, but without the dependency these properties have no effect.

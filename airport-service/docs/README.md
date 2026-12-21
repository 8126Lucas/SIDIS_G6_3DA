# Airport Service (`airport-service`) — Technical Documentation

This folder documents the behavior that is currently implemented in code for the `airport-service` microservice.

---

## 1. Scope and Responsibilities

The service is a Spring Boot microservice focused on the registry of airports used by the company network.

Current implemented responsibilities:

* Register airports with location, facilities, runways, certifications, contacts, and photos.
* Bulk import airports from a CSV file (OpenCSV).
* Add certifications to an existing airport.
* Query airports by IATA code and by filters (city, country, name).
* Change airport status and update airport details (name, operational hours, contacts).
* Group airports by country, city or region.
* List the routes departing from or arriving at an airport and rank airports by number of routes using `route-service` data.
* Validate the Keycloak JWT of every request (OAuth2 resource server) and authorise each endpoint by realm role.
* Return standardized API errors via `GlobalExceptionHandler`.

Important implementation notes:

* **CQRS (iteration 2).** Commands write to PostgreSQL (`airport_db`); after the transaction commits, a `AirportEventPublisher` sends a `AirportChangedEvent` (the whole read model, with its JPA `@Version`) to `airport.exchange`, and `AirportRedisProjector` stores it in Redis unless Redis already has the same or a newer version. Reads go through `AirportQueryService` and Redis. On every start, `Bootstrap` republishes every row, so Redis is rebuilt from PostgreSQL. Details: [`../../docs/data-architecture-cqrs.md`](../../docs/data-architecture-cqrs.md).
* **Security (WP4, #58).** `AirportSecurityConfig` makes the service an OAuth2 resource server: `JwtDecoderConfig` checks signature (Keycloak JWKS), issuer, expiry and that `aud` contains `airport-service`; `KeycloakJwtConverter` maps the realm roles; `@PreAuthorize` is enforced (`@EnableMethodSecurity`) and a denied role answers `403` (section 2.1). Calls to other services carry this service's own Keycloak token (Client Credentials).
* There is optimistic locking on `Airport` via `@Version`; conflicts map to `409`.
* `GET /api/airports/{iataCode}` answers `404` (`ResourceNotFoundException`) for an unknown airport. The other lookups of a missing airport (inside `AirportService`) still throw `DomainException` (`409 Conflict`).
* `POST /api/airports` validates the request with Bean Validation (`@NotBlank`/`@NotNull` on the main fields, location and facilities); the certification request checks that the expiry is not before the start. Runways, certifications, contacts and photos may be omitted (`null` is treated as an empty list).
* Every request (except `/actuator/health`, `/actuator/info`, `/actuator/prometheus`, the OpenAPI paths and `/error`) needs a valid Keycloak token, otherwise `401`, also on direct calls to the service port.
* Calls to `route-service` have 2-second timeouts. The client methods are marked `@Retryable`, but `@EnableRetry` is missing, so they are not retried.
* The `UseCaseLoggingAdvice` pointcut does not match `AirportService` (see `domain-and-resilience.md`, section 6).

---

## 2. Runtime and Configuration

| Resource / Parameter | Current Value | Description |
| :--- | :--- | :--- |
| Service Port | `8091` (instance 1, PC3), `8092` (instance 2, PC4) | `server.port`, overridden by `SERVER_PORT` in `docker-compose.yml` |
| API Prefix | `/api/airports` | Base mapping in `AirportController` |
| Write database | PostgreSQL `jdbc:postgresql://${IP_PC5}:5432/airport_db` | User and password from `DB_USERNAME` / `DB_PASSWORD` (no default); tables created by Hibernate (`ddl-auto=update`) |
| Read database | Redis cluster `${SPRING_REDIS_CLUSTER_NODES}` (profile `docker`) | Default `localhost:6385,localhost:6386,localhost:6387`; in the lab `redis-airport-1..3`; hash `Airport`. Without the `docker` profile: standalone Redis on `localhost:6379` (`6385` with the `test` profile) |
| Message broker | RabbitMQ `${IP_PC5}:5672,${IP_PC5}:5673,${IP_PC3}:5674` (plain AMQP, without `mtls`); with `mtls`: `${IP_PC5}:5671,${IP_PC5}:5675,${IP_PC3}:5676` over AMQPS | User from `RABBITMQ_USERNAME` / `RABBITMQ_PASSWORD` (no default); Overridden by `SPRING_RABBITMQ_ADDRESSES` in `docker-compose.yml`; exchange `airport.exchange` |
| Profiles | `docker,mtls` (set in `docker-compose.yml`), `test` (CI) | `application-mtls.properties`: HTTPS with client certificate, mTLS clients, AMQPS. `application-docker.properties`: Redis cluster. `application-test.properties`: PostgreSQL, Eureka, RabbitMQ and Redis on `localhost` |
| Metrics | `/actuator/prometheus`, `/actuator/health` | Scraped by Prometheus; public (no token) |
| Schema Strategy | `update` | `spring.jpa.hibernate.ddl-auto` |
| OpenAPI Docs | `/api/docs` | springdoc API docs path |
| Swagger UI | `/api/swagger-ui` | springdoc Swagger UI path |
| Service Registry | `${EUREKA_URL_1},${EUREKA_URL_2}` | Both discovery nodes (`prefer-ip-address=true`); registers with `${IP_PC<n>}` as its address |
| Token issuer / JWKS | `aisafe.security.issuer-uri` ← `KEYCLOAK_ISSUER_URI`, `aisafe.security.jwk-set-uri` | Default `http://localhost:8180/realms/aisafe`; Docker `http://${IP_PC1}:8180/realms/aisafe` |
| Audience | `aisafe.security.audience=airport-service` | Tokens without it in `aud` get `401` |
| Client Credentials | `aisafe.security.client-id=airport-service`, `client-secret` ← `AIRPORT_SERVICE_CLIENT_SECRET` | Token endpoint `aisafe.security.token-uri` (default `<issuer>/protocol/openid-connect/token`) |
| Outgoing Call Timeouts | `2000` ms connect / `2000` ms read | `GlobalRestClientConfig` |
| mTLS (profile `mtls`) | SSL bundle `internal`: `PKI_KEYSTORE_LOCATION` (default `file:/pki/keystore.p12`), `PKI_TRUSTSTORE_LOCATION` (default `file:/pki/truststore.p12`), `PKI_STORE_PASSWORD` | `server.ssl.client-auth=need`; the load-balanced `RestClient` presents the service certificate; registers in Eureka as secure (`https`). Certificates from `pki/generate-certs.sh`, see [`docs/security-mtls-and-secrets.md`](../../docs/security-mtls-and-secrets.md) |
| Tracing and logs (#60) | `OTLP_TRACING_ENDPOINT` (default `http://localhost:4318/v1/traces`), `OTLP_LOGGING_ENDPOINT` (default `http://localhost:3100/otlp/v1/logs`), `management.tracing.sampling.probability=1.0` | Spans to Jaeger and logs to Loki over OTLP HTTP, in one trace with the gateway and the other services: HTTP server, `RestClient`, RabbitMQ publish and listen. `AccessLogFilter` writes one line per request (method, path without query, status, ms); logs carry `trace_id`, `span_id` and the MDC key `sagaId`. `TelemetryMaskingConfig` masks JWTs, `Bearer`/`Basic` credentials, passwords and secrets before export (RGPD). `TraceVolumeLimitConfig` cuts attribute values (stack traces) at 4 096 characters and exports at most 100 spans per trace per instance, so a redelivery loop cannot fill Jaeger. Package `com.sidis.airportservice.Airport.infrastructure.tracing`; see [`docs/observability-tracing-and-logs.md`](../../docs/observability-tracing-and-logs.md) |

### 2.1. Roles per Endpoint (enforced)

| Endpoint | `@PreAuthorize` roles | User story (comment in code) |
| :--- | :--- | :--- |
| `POST /api/airports` | `ADMIN` | US106/US207 |
| `POST /api/airports/{iataCode}/certifications` | `FLIGHT_PLANNER`, `ADMIN` | — |
| `GET /api/airports/{iataCode}` | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR`, `SERVICE` | US107 |
| `GET /api/airports` | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR` | US108 |
| `PATCH /api/airports/{iataCode}/status` | `ADMIN` | US109 |
| `PATCH /api/airports/{iataCode}/details` | `FLIGHT_PLANNER`, `ADMIN` | US208 |
| `GET /api/airports/{iataCode}/routes` | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR` | US209 |
| `GET /api/airports/busiest` | `ADMIN`, `AUDITOR` | US210 |
| `GET /api/airports/grouped` | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR` | US211 |
| `POST /api/airports/import` | `ADMIN` | US225 |

`ADMIN` is on every endpoint and `AUDITOR` on every `GET` with a role rule. `SERVICE` marks the endpoints other services call with their service token. A missing or invalid token gets `401`, a role not listed gets `403`. Full matrix: [`../../docs/security-access-matrix.md`](../../docs/security-access-matrix.md).

External client base URLs configured in code (resolved through Eureka via `@LoadBalanced` `RestClient.Builder`):

* `route-service`: `http://route-service`

All outgoing calls go through `ServiceTokenInterceptor`, which adds this service's Keycloak service token (Client Credentials, `ServiceTokenProvider`; see [`ADR-006`](../../docs/architecture/decisions/ADR-006-user-token-vs-service-token.md)). `PeerForwarder` keeps the user's token.

API Gateway routing (clients call HAProxy at `https://192.168.137.1`, which forwards to one of the two gateways):

* `/api/airports/**` is routed to `lb://airport-service` after the gateway validates the Keycloak JWT; the `Authorization` header is forwarded unchanged.

---

## 3. Documentation Index

This `docs/` directory is organized as follows:

* `api-specification.md`: Real API contract implemented by the controller and services.
* `domain-and-resilience.md`: Domain model, lifecycle rules, integrations, exception mapping, and concurrency notes.
* `architecture/architecture-c4-level3.md`: Component-level architecture aligned with current classes.
* `architecture/architecture-c4-level3.puml`: PlantUML source of the architecture diagram.
* `sequence-diagrams/README.md`: Dynamic behavior narrative for read, write, and inter-service flows.
* `sequence-diagrams/scenario-1-query-airports.puml`: Sequence for read and grouping flows.
* `sequence-diagrams/scenario-2-register-airport.puml`: Sequence for airport registration, status change, and CSV import.
* `sequence-diagrams/scenario-3-route-analytics.puml`: Sequence for flows that depend on `route-service`.

---

## 4. Quick Start

Run locally:

```bash
./mvnw spring-boot:run
```

Call the API through the gateway (requires a token from Keycloak, realm `aisafe`, client `aisafe-web`):

```bash
curl -k -H "Authorization: Bearer <token>" https://192.168.137.1/api/airports/OPO
```

Calling the service port directly: with the `mtls` profile (Docker) only `https://localhost:8091/api/...` with a client certificate of the group's CA is accepted (no certificate: TLS handshake refused; plain `http://`: `400`), and then without a valid token it returns `401`; with both it behaves as through the gateway. Without `mtls` (`test` profile) the port is plain `http://` and only the token is checked.


Open Swagger UI:

* URL: `http://localhost:8091/api/swagger-ui`
* The OpenAPI document at `/api/docs` is not in the filter's exemption list (it only exempts paths containing `/api-docs`), so the spec request returns `403`.

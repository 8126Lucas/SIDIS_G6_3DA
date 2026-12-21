# Route Service (`route-service`) — Technical Documentation

This folder documents the behavior that is currently implemented in code for the `route-service` microservice.

---

## 1. Scope and Responsibilities

The service is a Spring Boot microservice focused on the company route network (origin/destination airport pairs).

Current implemented responsibilities:

* Create routes between two operational airports validated through `airport-service`.
* Update a route's destination, estimated flight time, status, and history (used by `flight-service` to count route usage).
* Query routes by id, by origin airport, and by origin/destination filters.
* List active routes sorted by popularity or distance, and find routes for the same origin/destination pair.
* Calculate the total distance of the route network.
* Export the route network as GeoJSON and KML (US228).
* Validate the Keycloak JWT of every request (OAuth2 resource server) and authorise each endpoint by realm role.
* Return standardized API errors via `GlobalExceptionHandler`.

Important implementation notes:

* **CQRS (iteration 2).** Commands write to PostgreSQL (`route_db`); after the transaction commits, a `RouteEventPublisher` sends a `RouteChangedEvent` (the whole read model, with its JPA `@Version`) to `route.exchange`, and `RouteRedisProjector` stores it in Redis unless Redis already has the same or a newer version. Reads go through `RouteQueryService` and Redis. On every start, `Bootstrap` republishes every row, so Redis is rebuilt from PostgreSQL. Details: [`../../docs/data-architecture-cqrs.md`](../../docs/data-architecture-cqrs.md).
* **Security (WP4, #58).** `RouteSecurityConfig` makes the service an OAuth2 resource server: `JwtDecoderConfig` checks signature (Keycloak JWKS), issuer, expiry and that `aud` contains `route-service`; `KeycloakJwtConverter` maps the realm roles; `@PreAuthorize` is enforced (`@EnableMethodSecurity`) and a denied role answers `403` (section 2.1). Calls to other services carry this service's own Keycloak token (Client Credentials).
* `PATCH /api/routes/{routeId}` with no field to change answers `400`.
* There is optimistic locking on `Route` via `@Version`; conflicts map to `409`.
* Routes created through the API always get `distanceKm = 1.0` (hardcoded in the `Route` constructor).
* A missing route is reported as `DomainException` (`409 Conflict`), not `404`.
* `AircraftRestClientService`, `FlightRestClientService` and `PeerForwarder` exist but are not used by any endpoint.
* Every request (except `/actuator/health`, `/actuator/info`, `/actuator/prometheus`, the OpenAPI paths and `/error`) needs a valid Keycloak token, otherwise `401`, also on direct calls to the service port.
* Calls to `airport-service` have 2-second timeouts. The client methods are marked `@Retryable`, but `@EnableRetry` is missing, so they are not retried.

---

## 2. Runtime and Configuration

| Resource / Parameter | Current Value | Description |
| :--- | :--- | :--- |
| Service Port | `8131` (instance 1, PC4), `8132` (instance 2, PC5) | `server.port`, overridden by `SERVER_PORT` in `docker-compose.yml` |
| API Prefix | `/api/routes` | Base mapping in `RouteController` |
| Write database | PostgreSQL `jdbc:postgresql://${IP_PC5}:5432/route_db` | User and password from `DB_USERNAME` / `DB_PASSWORD` (no default); tables created by Hibernate (`ddl-auto=update`) |
| Read database | Redis cluster `${SPRING_REDIS_CLUSTER_NODES}` (profile `docker`) | Default `localhost:6391,localhost:6392,localhost:6393`; in the lab `redis-route-1..3`; hash `Route`. Without the `docker` profile: standalone Redis on `localhost:6379` (`6391` with the `test` profile) |
| Message broker | RabbitMQ `${IP_PC5}:5672,${IP_PC5}:5673,${IP_PC3}:5674` (plain AMQP, without `mtls`); with `mtls`: `${IP_PC5}:5671,${IP_PC5}:5675,${IP_PC3}:5676` over AMQPS | User from `RABBITMQ_USERNAME` / `RABBITMQ_PASSWORD` (no default); Overridden by `SPRING_RABBITMQ_ADDRESSES` in `docker-compose.yml`; exchange `route.exchange` |
| Profiles | `docker,mtls` (set in `docker-compose.yml`), `test` (CI) | `application-mtls.properties`: HTTPS with client certificate, mTLS clients, AMQPS. `application-docker.properties`: Redis cluster. `application-test.properties`: PostgreSQL (`route_db`), Eureka, RabbitMQ and Redis on `localhost` |
| Metrics | `/actuator/prometheus`, `/actuator/health` | Scraped by Prometheus; public (no token) |
| Schema Strategy | `update` | `spring.jpa.hibernate.ddl-auto` |
| Service Registry | `${EUREKA_URL_1},${EUREKA_URL_2}` | Both discovery nodes (`prefer-ip-address=true`); registers with `${IP_PC<n>}` as its address |
| Token issuer / JWKS | `aisafe.security.issuer-uri` ← `KEYCLOAK_ISSUER_URI`, `aisafe.security.jwk-set-uri` | Default `http://localhost:8180/realms/aisafe`; Docker `http://${IP_PC1}:8180/realms/aisafe` |
| Audience | `aisafe.security.audience=route-service` | Tokens without it in `aud` get `401` |
| Client Credentials | `aisafe.security.client-id=route-service`, `client-secret` ← `ROUTE_SERVICE_CLIENT_SECRET` | Token endpoint `aisafe.security.token-uri` (default `<issuer>/protocol/openid-connect/token`) |
| Outgoing Call Timeouts | `2000` ms connect / `2000` ms read | `GlobalRestClientConfig` |
| mTLS (profile `mtls`) | SSL bundle `internal`: `PKI_KEYSTORE_LOCATION` (default `file:/pki/keystore.p12`), `PKI_TRUSTSTORE_LOCATION` (default `file:/pki/truststore.p12`), `PKI_STORE_PASSWORD` | `server.ssl.client-auth=need`; the load-balanced `RestClient` presents the service certificate; gRPC server on `10131` (TLS, client certificate required); registers in Eureka as secure (`https`). Certificates from `pki/generate-certs.sh`, see [`docs/security-mtls-and-secrets.md`](../../docs/security-mtls-and-secrets.md) |
| Tracing and logs (#60) | `OTLP_TRACING_ENDPOINT` (default `http://localhost:4318/v1/traces`), `OTLP_LOGGING_ENDPOINT` (default `http://localhost:3100/otlp/v1/logs`), `management.tracing.sampling.probability=1.0` | Spans to Jaeger and logs to Loki over OTLP HTTP, in one trace with the gateway and the other services: HTTP server, `RestClient`, RabbitMQ publish and listen; gRPC server (`ObservationGrpcServerInterceptor`, `GrpcAccessLogInterceptor`). `AccessLogFilter` writes one line per request (method, path without query, status, ms); logs carry `trace_id`, `span_id` and the MDC key `sagaId`. `TelemetryMaskingConfig` masks JWTs, `Bearer`/`Basic` credentials, passwords and secrets before export (RGPD). `TraceVolumeLimitConfig` cuts attribute values (stack traces) at 4 096 characters and exports at most 100 spans per trace per instance, so a redelivery loop cannot fill Jaeger. Package `com.sidis.routeservice.Route.infrastructure.tracing`; see [`docs/observability-tracing-and-logs.md`](../../docs/observability-tracing-and-logs.md) |

### 2.1. Roles per Endpoint (enforced)

| Endpoint | `@PreAuthorize` roles | User story (comment in code) |
| :--- | :--- | :--- |
| `POST /api/routes` | `FLIGHT_PLANNER`, `ADMIN` | US110 |
| `PATCH /api/routes/{routeId}` | `FLIGHT_PLANNER`, `ADMIN`, `SERVICE` | US112 |
| `GET /api/routes/{routeId}/history` | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR` | US111 |
| `GET /api/routes/from/{airportIataCode}` | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR`, `SERVICE` | US113 |
| `GET /api/routes/{routeId:\\d+}` | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR`, `SERVICE` | US113 |
| `GET /api/routes` | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR`, `SERVICE` | US114 |
| `GET /api/routes/active` | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR` | US214 |
| `GET /api/routes/total-distance` | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR` | US215 |
| `GET /api/routes/export/geojson` | `ADMIN`, `AUDITOR` | — |
| `GET /api/routes/export/kml` | `ADMIN`, `AUDITOR` | — |
| `GET /api/routes/alternatives` | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR` | US216 |

`ADMIN` is on every endpoint and `AUDITOR` on every `GET` with a role rule. `SERVICE` marks the endpoints other services call with their service token. A missing or invalid token gets `401`, a role not listed gets `403`. Full matrix: [`../../docs/security-access-matrix.md`](../../docs/security-access-matrix.md).

External client base URLs configured in code (resolved through Eureka via the shared `@LoadBalanced` `RestClient.Builder`):

* `airport-service`: `http://airport-service`
* `aircraft-service`: `http://aircraft-service` (client not used)
* `flight-service`: `http://flight-service` (client has no methods)

All outgoing calls go through `ServiceTokenInterceptor`, which adds this service's Keycloak service token (Client Credentials, `ServiceTokenProvider`; see [`ADR-006`](../../docs/architecture/decisions/ADR-006-user-token-vs-service-token.md)). `PeerForwarder` keeps the user's token.

API Gateway routing (clients call HAProxy at `https://192.168.137.1`, which forwards to one of the two gateways):

* `/api/routes/**` is routed to `lb://route-service` after the gateway validates the Keycloak JWT; the `Authorization` header is forwarded unchanged.

---

## 3. Documentation Index

This `docs/` directory is organized as follows:

* `api-specification.md`: Real API contract implemented by the controller and services.
* `domain-and-resilience.md`: Domain model, lifecycle rules, integrations, exception mapping, and concurrency notes.
* `architecture/architecture-c4-level3.md`: Component-level architecture aligned with current classes.
* `architecture/architecture-c4-level3.puml`: PlantUML source of the architecture diagram.
* `sequence-diagrams/README.md`: Dynamic behavior narrative for read, write, and export flows.
* `sequence-diagrams/scenario-1-query-routes.puml`: Sequence for read flows.
* `sequence-diagrams/scenario-2-create-update-route.puml`: Sequence for route creation and update (depends on `airport-service`).
* `sequence-diagrams/scenario-3-export-network.puml`: Sequence for GeoJSON / KML export and total distance.

---

## 4. Quick Start

Run locally:

```bash
./mvnw spring-boot:run
```

Call the API through the gateway (requires a token from Keycloak, realm `aisafe`, client `aisafe-web`):

```bash
curl -k -H "Authorization: Bearer <token>" https://192.168.137.1/api/routes/active
```

Calling the service port directly: with the `mtls` profile (Docker) only `https://localhost:8131/api/...` with a client certificate of the group's CA is accepted (no certificate: TLS handshake refused; plain `http://`: `400`), and then without a valid token it returns `401`; with both it behaves as through the gateway. Without `mtls` (`test` profile) the port is plain `http://` and only the token is checked.


There is no Swagger UI: `springdoc-openapi` is not a dependency of this service. `application.properties` now sets `springdoc.api-docs.path` and `springdoc.swagger-ui.path`, but without the dependency these properties have no effect.

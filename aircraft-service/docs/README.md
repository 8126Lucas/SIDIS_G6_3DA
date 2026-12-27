# Aircraft Service (`aircraft-service`) — Technical Documentation

This folder documents the behavior that is currently implemented in code for the `aircraft-service` microservice.

---

## 1. Scope and Responsibilities

The service is a Spring Boot microservice focused on the aircraft model catalog and the company fleet (hangar).

Current implemented responsibilities:

* Register, update and look up aircraft models in the catalog (US101, US201, US202).
* Register aircraft instances in the hangar and change their availability via Event Sourcing (US102, US105).
* Query aircraft by registration and by filters (model, status, manufacturing date) (US103, US104).
* Find routes compatible with an aircraft using `route-service` data (US203).
* Rank the top 5 aircraft models by flight assignments or flight hours (US204).
* Provide fleet analytics: availability, status summary, operational hours (US205, US206).
* Provide fuel efficiency metrics per aircraft and per route (US227).
* Validate the Keycloak JWT of every request (OAuth2 resource server) and authorize each endpoint by realm role.
* Return standardized API errors via `GlobalExceptionHandler`.

Important implementation notes:

* **CQRS + Event Sourcing (iteration 3).** `Aircraft` state is mutated exclusively by appending immutable domain events to PostgreSQL (`aircraft_events` via `EventStoreImpl` with `schema_version` and `AircraftEventUpcaster`) and rehydrating the aggregate (`Aircraft.rehydrate(...)`). Sync events are published to RabbitMQ; `AircraftRedisProjector` projects them into the Redis cluster (and supports full read-model reconstruction via `rebuildFromEventStore()`), while every read and analytics endpoint queries Redis. `AircraftModel` remains a relational entity in `aircraft_models_catalog`. Details: [`../../docs/data-architecture-cqrs.md`](../../docs/data-architecture-cqrs.md), `ADR-003-shared-postgres-event-store.md`, and `ADR-004-event-sourcing-and-upcasting.md`.
* `Bootstrap` seeds `aircraft_models_catalog` and initial `aircraft_events` streams when empty, and then on **every** start rehydrates all aircraft streams and republishes sync events to RabbitMQ so Redis is rebuilt from the event store. The read models have `@Indexed` fields (`modelName`, `status`, ...), so lookups such as `GET /api/catalog/{modelName}` work.
* **Known gaps (checked by running commit `5240749`):**
  * `GET /api/hangar/analytics/fuel-efficiency` answers `500` once flights exist (`NullPointerException` on a `Double` from `FlightClientDTO`, because `flight-service` does not return `range`/`flightHours`).
* **Security (WP4, #58).** `AircraftSecurityConfig` makes the service an OAuth2 resource server: `JwtDecoderConfig` checks signature (Keycloak JWKS), issuer, expiry and that `aud` contains `aircraft-service`; `KeycloakJwtConverter` maps the realm roles and `@PreAuthorize` checks them (section 2.1). An invalid token gets `401`, a denied role `403`. Calls to other services carry this service's own Keycloak token, and published RabbitMQ messages carry the user in `x-principal` (for the event store).
* Optimistic concurrency on `Aircraft` is enforced via `UNIQUE (aggregate_id, version)` in `aircraft_events` (conflicts map to `409`).
* Every request (except `/actuator/health`, `/actuator/info`, `/actuator/prometheus`, the OpenAPI paths and `/error`) needs a valid Keycloak token, otherwise `401`, also on direct calls to the service port. `/error` is open, so errors keep their real status.
* The utilization view (`/api/hangar/view/utilization`) now has a placeholder `utilization.html` template that does not render the computed data.
* Some calls to other services target endpoints or fields that are not exposed by those services (see `domain-and-resilience.md`, section 4).
* REST connect and read timeouts are 900 ms each. Each gRPC attempt has a 900 ms deadline. Resilience4j retries a read once on a transient failure.
* `GET /api/hangar/aircraft/{registrationNumber}` asks other instances of the service (`PeerForwarder`) when the aircraft is not in Redis (see `domain-and-resilience.md`, section 6). Since both instances share the same Redis cluster, a peer normally finds nothing more.

---

## 2. Runtime and Configuration

| Resource / Parameter | Current Value | Description |
| :--- | :--- | :--- |
| Service Port | `8081` (instance 1, PC2), `8082` (instance 2, PC5) | `server.port`, overridden by `SERVER_PORT` in `docker-compose.yml` |
| API Prefixes | `/api/hangar`, `/api/catalog` | Base mappings in `HangarController` and `ModelCatalogController` |
| Write database | PostgreSQL `jdbc:postgresql://${IP_PC5}:5432/aircraft_db` | User and password from `DB_USERNAME` / `DB_PASSWORD` (no default); stores `aircraft_events` (Event Store) and `aircraft_models_catalog` |
| Read database | Redis cluster `${SPRING_REDIS_CLUSTER_NODES}` (profile `docker`) | Default `localhost:6379,6380,6381`; hashes `Aircraft` and `AircraftModel`. Without the `docker` profile: standalone Redis on `localhost:6379` |
| Profiles | `docker,mtls` (set in `docker-compose.yml`), `test` (CI) | `application-mtls.properties`: HTTPS with client certificate, mTLS clients, AMQPS. `application-docker.properties`: Redis cluster. `application-test.properties`: PostgreSQL, Eureka, RabbitMQ and Redis on `localhost` |
| Message broker | RabbitMQ `${IP_PC5}:5672,${IP_PC5}:5673,${IP_PC3}:5674` (plain AMQP, without `mtls`); with `mtls`: `${IP_PC5}:5671,${IP_PC5}:5675,${IP_PC3}:5676` over AMQPS | User from `RABBITMQ_USERNAME` / `RABBITMQ_PASSWORD` (no default); Exchanges `aircraft.exchange`, `aircraftmodel.exchange` |
| Metrics | `/actuator/prometheus`, `/actuator/health` | Scraped by Prometheus; public (no token) |
| OpenAPI Docs | `/api/docs` | springdoc API docs path |
| Swagger UI | `/api/swagger-ui` | springdoc Swagger UI path |
| Service Registry | `${EUREKA_URL_1},${EUREKA_URL_2}` | Both discovery nodes; registers with `${IP_PC<n>}` as its address |
| Outgoing Call Timeouts | `900` ms connect / `900` ms read | `GlobalRestClientConfig` |
| mTLS (profile `mtls`) | SSL bundle `internal`: `PKI_KEYSTORE_LOCATION` (default `file:/pki/keystore.p12`), `PKI_TRUSTSTORE_LOCATION` (default `file:/pki/truststore.p12`), `PKI_STORE_PASSWORD` | `server.ssl.client-auth=need`; the load-balanced `RestClient` presents the service certificate; gRPC server on `10081` (TLS, client certificate required) and gRPC client to `route-service`; registers in Eureka as secure (`https`). Certificates from `pki/generate-certs.sh`, see [`docs/security-mtls-and-secrets.md`](../../docs/security-mtls-and-secrets.md) |
| Tracing and logs (#60) | `OTLP_TRACING_ENDPOINT` (default `http://localhost:4318/v1/traces`), `OTLP_LOGGING_ENDPOINT` (default `http://localhost:3100/otlp/v1/logs`), `management.tracing.sampling.probability=1.0` | Spans to Jaeger and logs to Loki over OTLP HTTP, in one trace with the gateway and the other services: HTTP server, `RestClient`, RabbitMQ publish and listen; gRPC server (`ObservationGrpcServerInterceptor`, `GrpcAccessLogInterceptor`) and client to `route-service`. `AccessLogFilter` writes one line per request (method, path without query, status, ms); logs carry `trace_id`, `span_id` and the MDC key `sagaId`. `TelemetryMaskingConfig` masks JWTs, `Bearer`/`Basic` credentials, passwords and secrets before export (RGPD). `TraceVolumeLimitConfig` cuts attribute values (stack traces) at 4 096 characters and exports at most 100 spans per trace per instance, so a redelivery loop cannot fill Jaeger. Package `com.sidis.aircraftservice.infrastructure.tracing`; see [`docs/observability-tracing-and-logs.md`](../../docs/observability-tracing-and-logs.md) |
| Token issuer / JWKS | `aisafe.security.issuer-uri` ← `KEYCLOAK_ISSUER_URI`, `aisafe.security.jwk-set-uri` | Default `http://localhost:8180/realms/aisafe`; Docker `http://${IP_PC1}:8180/realms/aisafe` |
| Audience | `aisafe.security.audience=aircraft-service` | Tokens without it in `aud` get `401` |
| Client Credentials | `aisafe.security.client-id=aircraft-service`, `client-secret` ← `AIRCRAFT_SERVICE_CLIENT_SECRET` | Token endpoint `aisafe.security.token-uri` (default `<issuer>/protocol/openid-connect/token`) |

### 2.1. Roles per Endpoint (enforced)

| Endpoint                                                          | `@PreAuthorize` roles                                                                                                                 |
|:------------------------------------------------------------------|:--------------------------------------------------------------------------------------------------------------------------------------|
| `GET /api/catalog/{modelName}`                                    | any valid token                                                                                                                       |
| `POST /api/catalog/model`                                         | `ADMIN`                                                                                                                               |
| `PATCH /api/catalog/model/{modelName}`                            | `ADMIN`                                                                                                                               |
| `GET /api/catalog/rankings`                                       | any valid token                                                                                                                       |
| `POST /api/hangar/aircraft`                                       | `FLIGHT_PLANNER`, `ADMIN`                                                                                                             |
| `GET /api/hangar/aircraft/{registrationNumber}`                   | `FLIGHT_PLANNER`, `MAINTENANCE_ENGINEER`, `ADMIN`, `AUDITOR`, `SERVICE`                                                               |
| `GET /api/hangar/aircraft/{registrationNumber}/status`            | any valid token                                                                                                                       |
| `PATCH /api/hangar/aircraft/{registrationNumber}`                 | `ADMIN`                                                                                                                               |
| `GET /api/hangar/aircraft`                                        | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR`, `SERVICE`                                                                                       |
| `GET /api/hangar/aircraft/{registrationNumber}/compatible-routes` | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR`                                                                                                  |
| `GET /api/hangar/analytics/aircraft-availability`                 | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR`                                                                                                  |
| `GET /api/hangar/analytics/status-summary`                        | `FLIGHT_PLANNER`, `ADMIN`, `AUDITOR`, `SERVICE`                                                                                       |
| `GET /api/hangar/analytics/fuel-efficiency`                       | `ADMIN`, `AUDITOR`                                                                                                                    |
| `GET /api/hangar/analytics/operational-hours`                     | `ADMIN`, `AUDITOR`                                                                                                                    |
| `GET /api/hangar/analytics/fuel-efficiency/aircraft`              | `ADMIN`, `AUDITOR`                                                                                                                    |
| `GET /api/hangar/analytics/fuel-efficiency/routes`                | `ADMIN`, `AUDITOR`                                                                                                                    |
| `GET /api/hangar/aircraft-features`                               | `ADMIN`, `AUDITOR`                                                                                                                    |
| `GET /api/hangar/view/utilization`                                | `ADMIN`, `AUDITOR`                                                                                                                    |
| `GET /api/v3/aircraft/{id}/state?at={ISO-8601 timestamp}`         | `ADMIN`, `ATCC`, `BACKOFFICE`, `MAINTENANCE_SUPERVISOR`, `MAINTENANCE_TECHNICIAN`,`FLIGHT_PLANNER`, `MAINTENANCE_ENGINEER`, `AUDITOR` |

`ADMIN` is on every endpoint and `AUDITOR` on every `GET` with a role rule. `SERVICE` marks the endpoints other services call with their service token. A missing or invalid token gets `401`, a role not listed gets `403`. Full matrix: [`../../docs/security-access-matrix.md`](../../docs/security-access-matrix.md).

External client base URLs configured in code (resolved through Eureka via `@LoadBalanced` `RestClient.Builder`):

* `flight-service`: `http://flight-service`
* `route-service`: `http://route-service`

All outgoing calls go through `ServiceTokenInterceptor`, which adds this service's Keycloak service token (Client Credentials, `ServiceTokenProvider`; see [`ADR-006`](../../docs/architecture/decisions/ADR-006-user-token-vs-service-token.md)). `PeerForwarder` keeps the user's token.

API Gateway routing (clients call HAProxy at `https://192.168.137.1`, which forwards to one of the two gateways):

* `/api/hangar/**` and `/api/catalog/**` are routed to `aircraft-service` after the gateway validates the Keycloak JWT; the `Authorization` header is forwarded unchanged.

---

## 3. Documentation Index

This `docs/` directory is organized as follows:

* `api-specification.md`: Real API contract implemented by controllers and services.
* `domain-and-resilience.md`: Domain model, event sourcing & upcasting rules, lifecycle transitions, integrations, exception mapping, concurrency, and security notes.
* `architecture/architecture-c4-level3.md`: Component-level architecture aligned with current classes.
* `architecture/architecture-c4-level3.puml`: PlantUML source of the architecture diagram.
* `sequence-diagrams/README.md`: Dynamic behavior narrative for read, write (event-sourced), and inter-service flows.
* `sequence-diagrams/scenario-1-query-aircraft.puml`: Sequence for read/analytics flows.
* `sequence-diagrams/scenario-2-register-aircraft.puml`: Sequence for event-sourced aircraft registration and availability change.
* `sequence-diagrams/scenario-3-route-analytics.puml`: Sequence for flows that depend on `route-service` and `flight-service`.
* `ADR-003-shared-postgres-event-store.md`: Architectural decision on using shared PostgreSQL for the `aircraft_events` store.
* `ADR-004-event-sourcing-and-upcasting.md`: Architectural decision on Event Sourcing, Redis read-model replay, and event schema upcasting.
* [`../../docs/data-architecture-cqrs.md`](../../docs/data-architecture-cqrs.md): global description of the CQRS split, the RabbitMQ events and the Redis cluster.

---

## 4. Quick Start

The service needs PostgreSQL, a Redis cluster and RabbitMQ (see section 2). In the lab they are started by the `pc1`, `pc2`, `pc3` and `pc5` profiles of `docker-compose.yml`; the instances run on PC2 and PC5:

```bash
docker compose --profile pc2 up -d    # aircraft-service-1 (8081)
docker compose --profile pc5 up -d    # aircraft-service-2 (8082)
```

Call the API through HAProxy (requires a token from Keycloak, realm `aisafe`, client `aisafe-web`):
```bash
curl -k -H "Authorization: Bearer <token>" https://192.168.137.1/api/hangar/aircraft/D-ABXA
```

Calling the service port directly: with the `mtls` profile (Docker) only `https://<IP_PC2>:8081/api/...` with a client certificate of the group's CA is accepted (no certificate: TLS handshake refused; plain `http://`: `400`), and then without a valid token it returns `401`; with both it behaves as through the gateway. Without `mtls` (`test` profile) the port is plain `http://` and only the token is checked.

Inspect the read model: `redis-cli -c -p 6379 HGETALL Aircraft:D-ABXA`. Inspect the queues: RabbitMQ management on `http://<IP_PC5>:15672` (account from `RABBITMQ_USERNAME` / `RABBITMQ_PASSWORD`; the management UI is plain HTTP).

Open Swagger UI:
- URL: `http://localhost:8081/api/swagger-ui`
- The UI page loads, but the OpenAPI document at `/api/docs` is not in the filter's exemption list (it only exempts paths containing `/api-docs`), so the spec request returns `403`.
# Airport Service (`airport-service`) — C4 Level 3 Component View (As Implemented)

This document describes the current internal component architecture at C4 Level 3 based on implemented classes.

---

## 1. Current Component Responsibilities

The `airport-service` currently exposes one controller and the following main application services:

* **`AirportSecurityConfig`**
   * Stateless `SecurityFilterChain` as an OAuth2 resource server (`JwtDecoderConfig`, `KeycloakJwtConverter`, `@EnableMethodSecurity`): `401` without a valid token, `403` for a denied role.
* **`AirportController`** (`/api/airports`)
   * Registration (`POST /`), CSV import (`POST /import`), certifications (`POST /{iataCode}/certifications`).
   * Queries (`GET /{iataCode}`, `GET /`, `GET /grouped`).
   * Updates (`PATCH /{iataCode}/status`, `PATCH /{iataCode}/details`).
   * Route analytics (`GET /{iataCode}/routes`, `GET /busiest`).
* **`AirportService`** (`@UseCase`) — command side
   * Registration rules (IATA format, uniqueness), status and detail updates, certifications. Saves the `Airport` in PostgreSQL and raises an `AirportChangedEvent`.
* **`AirportQueryService`** — query side (iteration 2)
   * Lookup by IATA code, search, grouping, busiest airports and routes per airport, read from Redis (route data still comes from `route-service`).
* **`AirportReadRepository`** / **`AirportReadModelMapper`** / **`AirportReadModel`**
   * Spring Data Redis over the airport Redis cluster (`Airport:<iataCode>`, `status`, `city` and `country` indexed); the read model carries the JPA `@Version`.
* **`AirportEventPublisher`** / **`AirportRedisProjector`** / **`RabbitMQConfig`**
   * After the transaction commits, the publisher sends the event to `airport.exchange` (`airport.event.updated`); the projector (`airport.sync.queue`, concurrency 1) stores it in Redis unless Redis already holds the same or a newer version.
* **`AirportCsvService`**
   * Parses CSV rows (OpenCSV) into `Airport` aggregates; persistence is delegated back to `AirportService`.
* **`RouteRestClientService`**
   * `RestClient` adapter for `route-service` with one Resilience4j retry on transient read failures.
* **`PeerForwarder`**
   * Forwards a GET to other instances of a service; not used by any controller.
* **`AirportRepository`**
   * Spring Data JPA over PostgreSQL (`airport_db`); the write model.
* **`Bootstrap`**
   * Seeds airports when needed, then republishes every airport on every start so Redis is rebuilt from PostgreSQL.
* **`GlobalExceptionHandler`**
   * Cross-cutting HTTP error normalization (`ErrorDetails`).
* **`UseCaseLoggingAdvice`**
   * AOP logging aspect intended for `@UseCase` classes (its pointcut does not currently match `AirportService`).

External integration clients:

* `RouteRestClientService` -> `route-service`
* Built from the shared `GlobalRestClientConfig` builder (900 ms connect and read timeouts, `ServiceTokenInterceptor` adding the Keycloak service token from `ServiceTokenProvider`).

---


## 2. Architecture Diagram Source

PlantUML source file:

* `architecture-c4-level3.puml`

---

## 3. Data Flow and Dependencies

1. Inbound requests arrive through the API Gateway for `/api/airports/**`; the gateway validates the JWT and forwards it, and the service validates it again (`401`) and checks the role (`403`).
2. Commands go from `AirportController` to `AirportService`, which saves through `AirportRepository` (PostgreSQL); after commit, `AirportEventPublisher` sends the change to RabbitMQ and `AirportRedisProjector` writes it to Redis. Queries go to `AirportQueryService`, which reads `AirportReadRepository` (Redis).
3. The CSV import goes through `AirportCsvService` to build the aggregates, then calls `AirportService.execute(...)` once per airport.
4. Airport routes and busiest airports call `route-service` through `RouteRestClientService`.
5. `flight-service` and `route-service` call `GET /api/airports/{iataCode}` to validate airports.
6. Exceptions are transformed by `GlobalExceptionHandler` into `ErrorDetails` payloads.

# Route Service (`route-service`) — C4 Level 3 Component View (As Implemented)

This document describes the current internal component architecture at C4 Level 3 based on implemented classes.

---

## 1. Current Component Responsibilities

The `route-service` currently exposes one controller and the following main application services:

* **`RouteSecurityConfig`**
   * Stateless `SecurityFilterChain` as an OAuth2 resource server (`JwtDecoderConfig`, `KeycloakJwtConverter`, `@EnableMethodSecurity`): `401` without a valid token, `403` for a denied role.
* **`RouteController`** (`/api/routes`)
   * Creation and update (`POST /`, `PATCH /{routeId}`).
   * Queries (`GET /{routeId}`, `GET /{routeId}/history`, `GET /`, `GET /from/{airportIataCode}`, `GET /active`, `GET /alternatives`).
   * Network analytics and export (`GET /total-distance`, `GET /export/geojson`, `GET /export/kml`).
* **`RouteService`** (`@UseCase`) — command side
   * Creation rules (IATA format, distinct airports, unique name, operational airports), updates, status transitions and history replacement. Saves the `Route` in PostgreSQL and raises a `RouteChangedEvent`.
* **`RouteQueryService`** — query side (iteration 2; replaces `RouteSearchService` and the read methods of `RouteService`)
   * Lookups by id, details, history, routes per airport, search, active routes, total distance, alternatives and compatible routes, all read from Redis.
* **`RouteExportService`** (`@UseCase`)
   * GeoJSON and KML generation (US228), from the read side.
* **`RouteReadRepository`** / **`RouteReadModelMapper`** / **`RouteReadModel`**
   * Spring Data Redis over the route Redis cluster (`Route:<routeId>`, `status` and `iataCode` indexed); the read model carries the JPA `@Version`.
* **`RouteEventPublisher`** / **`RouteRedisProjector`** / **`RabbitMQConfig`**
   * After the transaction commits, the publisher sends the event to `route.exchange` (`route.event.updated`); the projector (`route.sync.queue`, concurrency 1) stores it in Redis unless Redis already holds the same or a newer version.
* **`AirportRestClientService`** / **`AircraftRestClientService`** / **`FlightRestClientService`**
   * `RestClient` adapters for `airport-service` (used), `aircraft-service` (not injected), and `flight-service` (no methods), built from the shared `GlobalRestClientConfig` builder (900 ms connect and read timeouts, `ServiceTokenInterceptor` adding the Keycloak service token from `ServiceTokenProvider`). Resilience4j retries a read once on a transient failure.
* **`PeerForwarder`**
   * Forwards a GET to other instances of a service; not used by any controller.
* **`RouteRepository`**
   * Spring Data JPA over PostgreSQL (`route_db`); the write model.
* **`Bootstrap`**
   * Seeds routes when needed, then republishes every route on every start so Redis is rebuilt from PostgreSQL.
* **`GlobalExceptionHandler`**
   * Cross-cutting HTTP error normalization (`ErrorDetails`).
* **`UseCaseLoggingAdvice`**
   * AOP logging aspect intended for `@UseCase` classes (its pointcut does not currently match them).

External integration clients:

* `AirportRestClientService` -> `airport-service`
* `AircraftRestClientService` -> `aircraft-service` (unused)
* `FlightRestClientService` -> `flight-service` (empty)

---

## 2. Architecture Diagram Source

PlantUML source file:

* `architecture-c4-level3.puml`

---

## 3. Data Flow and Dependencies

1. Inbound requests arrive through the API Gateway for `/api/routes/**`; the gateway validates the JWT and forwards it, and the service validates it again (`401`) and checks the role (`403`).
2. Creation and update go from `RouteController` to `RouteService`, which validates the airports through `AirportRestClientService` and persists through `RouteRepository`.
3. Creation and update save the route in PostgreSQL; after commit, `RouteEventPublisher` sends the change to RabbitMQ and `RouteRedisProjector` writes it to Redis.
4. Read and analytics flows use `RouteQueryService` over `RouteReadRepository` (Redis).
5. Export flows use `RouteExportService`, which reads all routes and builds the GeoJSON / KML text.
6. `aircraft-service` and `airport-service` call the read endpoints of this service; `flight-service` reads a route and then patches its history when it schedules a flight.
7. Exceptions are transformed by `GlobalExceptionHandler` into `ErrorDetails` payloads.

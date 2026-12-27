# Aircraft Service (`aircraft-service`) — C4 Level 3 Component View (As Implemented)

This document describes the current internal component architecture at C4 Level 3 based on implemented classes.

---

## 1. Current Component Responsibilities

The `aircraft-service` currently exposes three controllers and the following main application services:

* **`AircraftSecurityConfig`**
  * Stateless `SecurityFilterChain` as an OAuth2 resource server (`JwtDecoderConfig`, `KeycloakJwtConverter`, `@EnableMethodSecurity`): `401` without a valid token, `403` for a denied role.
* **`ModelCatalogController`** (`/api/catalog`)
  * `POST /model`
  * `PATCH /model/{modelName}`
  * `GET /rankings?mode=` (US204).
  * `GET /{modelName}`.
* **`HangarController`** (`/api/hangar`)
  * Aircraft command and query operations under `/aircraft/**`.
  * Analytics under `/analytics/**`.
  * Feature search under `/aircraft-features`.
* **`HangarViewController`** (`/api/hangar/view`)
  * `GET /utilization` (Thymeleaf view, placeholder template).
* **Command & Event Sourcing side** (persists append-only domain events for `Aircraft` and relational state for `AircraftModel`, then publishes sync events):
  * **`AddModelUseCase`** / **`AircraftModelUpdater`**: create and update models (`aircraftmodel.event.created` / `.updated`).
  * **`AddAircraftUseCase`**: validates the model in PostgreSQL, appends `AircraftRegistered` (version `1`, `schemaVersion = 1`) via `EventStoreImpl`, rehydrates the aggregate, and publishes `aircraft.event.created`.
  * **`AircraftLifeCycleUpdaterService`**: loads the event stream, rehydrates the `Aircraft` aggregate, applies domain lifecycle transitions, appends the new event (`version + 1`) via `EventStoreImpl`, and publishes `aircraft.event.updated`.
  * **`Aircraft`**: event-sourced domain aggregate (POJO without JPA annotations) whose state is reconstructed exclusively through `rehydrate(List<AircraftEvent>)` and `apply(AircraftEvent)`.
  * **`AircraftEventUpcaster`**: migrates legacy event JSON payloads (`schemaVersion`) in memory before `Aircraft.apply(...)` processes them.
  * **`EventStoreImpl`** / **`AircraftEventJpaRepository`**: append-only persistence over PostgreSQL (`aircraft_events` table) with optimistic concurrency enforced by `UNIQUE(aggregate_id, version)`.
  * **`AircraftModelCommandRepository`**: Spring Data JPA over PostgreSQL (`aircraft_models_catalog`).
* **Query side** (reads only from Redis):
  * **`AircraftModelSearchService`**: model lookup by `modelName`.
  * **`AircraftSearchService`**: lookup, filtering, counts, feature filtering over `AircraftRedis`.
* **`RouteSearchService`**
  * Compatible-route filtering by capacity and range.
* **`FlightSearchService`**
  * Flight counts per aircraft from `flight-service`, used by the model ranking.
* **`FuelEfficiencyService`**
  * Fuel metrics per aircraft and per route.
* **`CalculationsService`**
  * Monthly utilization data for the view.
* **`AircraftQueryRepository`** / **`AircraftModelQueryRepository`**
  * Spring Data Redis over the Redis cluster: hashes `Aircraft:<registration>` and `AircraftModel:<modelName>` (read models `AircraftRedis`, `AircraftModelRedis`).
* **`RabbitMQConfig`**
  * Declares the topic exchanges `aircraft.exchange` and `aircraftmodel.exchange`, the durable queues `aircraft.sync.queue` and `aircraftmodel.sync.queue`, and the JSON message converter.
* **`AircraftRedisProjector`** / **`AircraftModelRedisProjector`**
  * `@RabbitListener`s that turn each sync event into the Redis hash. Both instances listen to the same queue, so each event is projected once. `AircraftRedisProjector` also exposes `rebuildFromEventStore()` to wipe Redis and deterministically reconstruct all `AircraftRedis` entries by rehydrating every event stream from `aircraft_events`.
* **`RedisConfig`**
  * `RedisTemplate` with String keys and JSON values.
* **`GlobalExceptionHandler`**
  * Cross-cutting HTTP error normalization (`ErrorDetails`).
* **`UseCaseLoggingAdvice`**
  * AOP logging of `@UseCase` classes (`@within` pointcut).

External integration clients:

* `RouteRestClientService` -> `route-service`
* `FlightRestClientService` -> `flight-service`
* `PeerForwarder` -> other `aircraft-service` instances (aircraft lookup on a local miss)
* All are built from the shared `GlobalRestClientConfig` builder (900 ms connect and read timeouts, `ServiceTokenInterceptor` adding the Keycloak service token from `ServiceTokenProvider`). Resilience4j retries a read once on a transient failure.

---

## 2. Architecture Diagram Source

PlantUML source file:

* `architecture-c4-level3.puml`

---

## 3. Data Flow and Dependencies

1. Inbound requests arrive through the API Gateway for `/api/hangar/**` and `/api/catalog/**`; the gateway validates the JWT and forwards it, and the service validates it again (`401`) and checks the role (`403`).
2. The resource server filter validates the Bearer token before any controller runs (`401` when missing or invalid).
3. Catalog commands go from `ModelCatalogController` to `AddModelUseCase` / `AircraftModelUpdater`, which save through `AircraftModelCommandRepository` and publish to `aircraftmodel.exchange`.
4. Aircraft registration calls `AddAircraftUseCase` (appending `AircraftRegistered` to `aircraft_events`) and then `AircraftLifeCycleUpdaterService` (rehydrating the stream and appending the availability event); both publish sync events to `aircraft.exchange`.
5. The projectors receive the events from the sync queues and save the read models in the Redis cluster. Whenever needed, `AircraftRedisProjector.rebuildFromEventStore()` can replay all streams from `aircraft_events` to rebuild Redis from scratch.
6. Read and analytics flows use `AircraftSearchService` / `AircraftModelSearchService` over the query repositories; a single-aircraft lookup that misses in Redis is passed to `PeerForwarder`.
7. `Bootstrap` seeds models (when `aircraft_models_catalog` is empty) and appends initial event streams via `EventStoreImpl` (when `aircraft_events` is empty). On every start, it rehydrates all aircraft from `aircraft_events` and republishes sync events to RabbitMQ so Redis is rebuilt cleanly.
8. Compatible routes, route fuel efficiency, model rankings (`assignments`) and the utilization view call `route-service` and/or `flight-service` through `RestClient` adapters.
9. Exceptions are transformed by `GlobalExceptionHandler` into `ErrorDetails` payloads.
# Aircraft Service — Sequence Diagrams and Dynamic Views (As Implemented)

This document describes runtime behavior aligned with the current code implementation.

---

## 1. Scenario 1: Read and Analytics Flows

### Description

Scenario 1 contains local read operations exposed by `HangarController`:

* **Flow A:** `GET /api/hangar/aircraft/{registrationNumber}` (US103)
* **Flow B:** `GET /api/hangar/aircraft?model=&status=&manufacturingDate=` (US104)
* **Flow C:** `GET /api/hangar/analytics/status-summary` (US205)
* **Flow D:** rejected requests (`401` without a valid token, `403` for a denied role)

In every flow the API Gateway first validates the JWT and forwards it unchanged; the service validates it again (signature, issuer, audience) and checks the role before the controller runs.

### Sequence Diagram Source

* `scenario-1-query-aircraft.puml`

### Key Steps

#### Flow A — Aircraft by Registration

1. Client requests one aircraft.
2. Controller delegates to `AircraftSearchService.spotAircraftInHangar(...)`.
3. Service calls `AircraftQueryRepository.findById(...)`, which reads the hash `Aircraft:<registration>` from Redis.
4. Missing aircraft throws `ResourceNotFoundException` → `404`.
5. Controller maps to `AircraftResponse` and returns `200 OK`.

#### Flow B — Filtered Search

1. Client sends optional filters and paging.
2. Controller builds a `PageRequest` and delegates to `findAircraftsMatchingFilter(...)`.
3. Service loads every `AircraftRedis` from Redis and filters them in memory (model name, status, manufacturing date).
4. Service cuts the requested page; controller returns page content as `200 OK`.

#### Flow C — Status Summary

1. Client requests the summary.
2. For each `AircraftAvailability`, the controller calls `countByAvailability(...)`.
3. `countByAvailability(...)` reads every `AircraftRedis` and counts those with that status in memory (the Redis `countByStatus` query is no longer used).
4. The controller returns the map as `200 OK`.

#### Flow D — Rejected Requests

1. A request without a valid `Authorization: Bearer` header is stopped by the gateway with `401` (empty body).
2. A direct call to the service port without a valid Bearer token is stopped by the resource server filter with `401` (empty body).
3. Paths containing `/actuator`, `/h2-console`, `/swagger-ui` or `/api-docs` are not checked.

---

## 2. Scenario 2: Register Aircraft and Change Availability

### Description

Scenario 2 describes the Event Sourcing write flows in `POST /api/hangar/aircraft` (US102) and `PATCH /api/hangar/aircraft/{registrationNumber}` (US105), as well as asynchronous projection into Redis.

### Sequence Diagram Source

* `scenario-2-register-aircraft.puml`

### Key Steps

1. Client sends `POST /api/hangar/aircraft` with model name, registration, dates, hours, and availability.
2. `@PreAuthorize` requires `FLIGHT_PLANNER` or `ADMIN` (`403` otherwise). The controller parses `availability` (`400` if invalid).
3. `AddAircraftUseCase` loads the model from PostgreSQL (`409` if missing), appends `AircraftRegistered` (`version = 1`, `schemaVersion = 1`) via `EventStoreImpl` (`aircraft_events`), rehydrates the aggregate via `Aircraft.rehydrate(...)`, and publishes `aircraft.event.created`.
4. `AircraftLifeCycleUpdaterService.changeAvailability(...)` loads the event stream, rehydrates the `Aircraft`, applies the requested availability transition, appends the new event (`version = 2`) via `EventStoreImpl`, and publishes `aircraft.event.updated`; the controller answers `201 Created`.
5. `AircraftRedisProjector` (on whichever instance takes the message from `aircraft.sync.queue`) writes `Aircraft:<registration>` to Redis. If Redis ever needs full recovery, `AircraftRedisProjector.rebuildFromEventStore()` replays all streams from `aircraft_events`.
6. `PATCH` requires `ADMIN` (`403` otherwise), validates path/body match (`409`), loads the event stream from `aircraft_events` (`404` if empty), rehydrates the `Aircraft` (running `AircraftEventUpcaster` on each event), applies the new availability, appends `version + 1` via `EventStoreImpl` (`409` on concurrent version conflict), publishes `aircraft.event.updated`, and returns `200 OK`; the projector then updates the Redis hash.

---

## 3. Scenario 3: Inter-Service Route Analytics

### Description

Scenario 3 describes flows that depend on other microservices:

* **Flow A:** `GET /api/hangar/aircraft/{registrationNumber}/compatible-routes` (US203) → `route-service`
* **Flow B:** `GET /api/hangar/analytics/fuel-efficiency/routes` (US227) → `flight-service` + `route-service`

### Sequence Diagram Source

* `scenario-3-route-analytics.puml`

### Key Steps

#### Flow A — Compatible Routes

1. Controller loads the aircraft locally (`404` if missing).
2. `RouteRestClientService` calls `GET /api/routes` on `route-service`; `ServiceTokenInterceptor` adds the service token.
3. `RouteSearchService` keeps routes with `routeRequirements.requiredCapacity <= aircraftCapacity` and `distanceKm <= aircraftRange`.
4. Controller returns `200 OK`.

#### Flow B — Fuel Efficiency per Route

1. `FuelEfficiencyService` calls `GET /api/flights` on `flight-service` (with the service token from `ServiceTokenInterceptor`).
2. Flights are grouped by `routeId`.
3. For each route, `GET /api/routes/{routeId}` is called on `route-service`.
4. The average L/km of the aircraft that flew the route is multiplied by `distanceKm`.
5. Controller returns `200 OK`.

Note:

* `FlightClientDTO` maps `aircraftRegistrationNumber` through `@JsonAlias`, so aircraft lookups by registration work.
* REST calls have 2-second timeouts and gRPC calls have a 3-second deadline. Transient failures get one retry. A persistent failure returns `500` and an open circuit returns `503`.
* Flow A reads capacity from `routeRequirements.requiredCapacity`; `originAirportIata` and `destinationAirportIata` are still `null` in the response.

---

## 4. Exception and Resilience Summary

| Exception Type | Current Mapping |
| :--- | :--- |
| `ResourceNotFoundException` | `404 Not Found` |
| `MethodArgumentNotValidException` | `400 Bad Request` |
| `HttpMessageNotReadableException` | `400 Bad Request` |
| `IllegalArgumentException` | `400 Bad Request` |
| `DomainException` | `409 Conflict` |
| `ObjectOptimisticLockingFailureException` | `409 Conflict` (`"The record was modified by another user."`) |
| `IllegalStateException` | `409 Conflict` |
| `Exception` | `500 Internal Server Error` |

Optimistic concurrency on `Aircraft` is enforced by the Event Store (`UNIQUE (aggregate_id, version)` in `aircraft_events`, mapping `DataIntegrityViolationException` to `DomainException` → `409`). Downstream `RestClient` reads have 2-second timeouts and one retry on transient failures. Unhandled failures map to `500`. The `401` from the gateway or from the service (missing or invalid token) is not an `ErrorDetails` payload; a denied role answers `403` as `ErrorDetails` (`Access Denied`).
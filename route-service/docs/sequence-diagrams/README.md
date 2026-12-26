# Route Service — Sequence Diagrams and Dynamic Views (As Implemented)

This document describes runtime behavior aligned with the current code implementation.

---

## 1. Scenario 1: Read Flows

### Description

Scenario 1 contains local read operations exposed by `RouteController`:

* **Flow A:** `GET /api/routes/{routeId}`
* **Flow B:** `GET /api/routes?origin=&destination=`
* **Flow C:** `GET /api/routes/active?sortBy=popularity|distance`

### Sequence Diagram Source

* `scenario-1-query-routes.puml`

### Key Steps

#### Flow A — Route by Id

1. Client requests one route.
2. Controller delegates to `RouteQueryService.getRouteDetails(...)`, which reads Redis.
3. Service calls `RouteRepository.findByRouteId(...)`.
4. Missing route throws `DomainException` → `409`.
5. Controller maps to `RouteResponse` and returns `200 OK`.

#### Flow B — Filtered Search

1. Client sends optional `origin` / `destination`.
2. Service validates the IATA format of the given filters (`409`).
3. Service reads candidates from Redis (by origin, else by destination, else all routes) and filters them in memory.
4. Controller returns the list as `200 OK`.

#### Flow C — Active Routes

1. Client sends the sort criteria (default `popularity`).
2. Service builds a `Sort` (`distanceKm` asc or `routeHistory.routeUsage` desc).
3. Repository executes `findByStatus(ACTIVE, sort)`; controller returns `200 OK`.

---

## 2. Scenario 2: Create and Update Route

### Description

Scenario 2 describes the write flows in `POST /api/routes` and `PATCH /api/routes/{routeId}`, which depend on `airport-service`.

### Sequence Diagram Source

* `scenario-2-create-update-route.puml`

### Key Steps

#### Flow A — Create Route

1. Client sends `POST /api/routes` with name, airports, flight time, type, and requirements.
2. Controller rejects missing `requirements` (`409`).
3. `RouteService` validates IATA codes, distinct airports, positive flight time, and unique name (`409`).
4. For each airport, `AirportRestClientService` calls `GET /api/airports/{iataCode}` on `airport-service` (with this service's service token); a `4xx` becomes `DomainException("Airport does not exist")` → `409`.
5. Non-operational airports are rejected (`409`).
6. Each airport DTO, including its location, is converted into an `AirportReference`.
7. The route is saved as `ACTIVE` with `distanceKm = 1.0` and `201 Created` is returned.

#### Flow B — Update Route

1. Client sends `PATCH /api/routes/{routeId}` with any of destination, flight time, status, history; if all four are missing the controller answers `400`.
2. Service loads the route (`409` if missing).
3. A new destination is validated and loaded from `airport-service` (`409` if missing or not operational).
4. Flight time and status changes are applied through domain methods; invalid transitions throw `IllegalStateException` → `409`.
5. A non-null `history` replaces the route history (this is how `flight-service` increments `routeUsage`).
6. The route is saved (version incremented) and `200 OK` is returned.

---

## 3. Scenario 3: Network Export and Total Distance

### Description

Scenario 3 describes the network-wide flows:

* **Flow A:** `GET /api/routes/export/geojson` (US228)
* **Flow B:** `GET /api/routes/export/kml` (US228)
* **Flow C:** `GET /api/routes/total-distance`

### Sequence Diagram Source

* `scenario-3-export-network.puml`

### Key Steps

#### Flow A / B — GeoJSON and KML Export

1. Controller delegates to `RouteExportService`.
2. Service loads all routes.
3. For each route, the origin and destination `AirportLocation` coordinates are written as a `LineString`.
4. Controller returns `200 OK` with `application/geo+json` or `application/vnd.google-earth.kml+xml`.

Note:

* Seeded routes carry the airport coordinates, so the export works on seeded data.
* A route without coordinates makes the GeoJSON export fail with `409` (`IllegalStateException`) and the KML export with `500` (`NullPointerException`).

#### Flow C — Total Distance

1. Service loads all routes and sums `distanceKm` (`null` → `0.0`).
2. Controller returns `{"totalDistanceKm": ...}` with `200 OK`.

---

## 4. Exception and Resilience Summary

| Exception Type | Current Mapping |
| :--- | :--- |
| `ResourceNotFoundException` | `404 Not Found` (only thrown by the unused `PeerForwarder`) |
| `MethodArgumentNotValidException` | `400 Bad Request` (not raised; no constraints) |
| `HttpMessageNotReadableException` | `400 Bad Request` |
| `IllegalArgumentException` | `400 Bad Request` |
| `DomainException` | `409 Conflict` |
| `ObjectOptimisticLockingFailureException` | `409 Conflict` |
| `IllegalStateException` | `409 Conflict` |
| Dependency timeout or outage, full bulkhead or open circuit | `503 Service Unavailable` |
| `Exception` | `500 Internal Server Error` |

Optimistic locking exists (`@Version` on `Route`) and conflicts map to `409`. Calls to `airport-service` have 900 ms connect and read timeouts and one retry on transient failures. The `401` from the gateway or from the service (missing or invalid token) is not an `ErrorDetails` payload; a denied role answers `403` as `ErrorDetails` (`Access Denied`).

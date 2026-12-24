# Aircraft Service — REST API Specification (As Implemented)

This document reflects the current implementation in `HangarController`, `ModelCatalogController`, `HangarViewController`, and related classes.

---

## 1. General Service Configuration

* **Base URL (via HAProxy and the API Gateway):** `https://192.168.137.1`

**Read side (iteration 2).** Every `GET` endpoint reads from Redis (`AircraftRedis`, `AircraftModelRedis`); `POST` and `PATCH` write to PostgreSQL and the change reaches Redis through RabbitMQ a moment later. See [`../../docs/data-architecture-cqrs.md`](../../docs/data-architecture-cqrs.md).
* **Base URL (service, local):** `http://localhost:8081`
* **API Prefixes:** `/api/hangar`, `/api/catalog`, `/api/v3/aircraft`
* **Content-Type:** `application/json`

### 1.1. Required Headers

| Header                                                   | Where it is checked                                                                                                                | Effect when missing / invalid                               |
|:---------------------------------------------------------|:-----------------------------------------------------------------------------------------------------------------------------------|:------------------------------------------------------------|
| `Authorization: Bearer <JWT>` (Keycloak, realm `aisafe`) | API Gateway (signature, issuer, expiry) and again in this service (`JwtDecoderConfig`: also `aud` must contain `aircraft-service`) | `401 Unauthorized` (empty body, `WWW-Authenticate: Bearer`) |

* The gateway forwards the `Authorization` header unchanged; no other header is needed.
* The `@PreAuthorize` roles (see `README.md`, section 2.1) are enforced; a valid token without an allowed role gets `403 Forbidden` (`ErrorDetails`, message `Access Denied`).
* `/actuator/health`, `/actuator/info`, `/actuator/prometheus` and the OpenAPI paths need no token.

---

## 2. Implemented Endpoints Summary

All endpoints additionally return `401` when the JWT is missing or invalid and `403` when the role is not allowed.

| Method  | Endpoint Path                                                 | Description                                                | User Story   | Status Codes               |
|:--------|:--------------------------------------------------------------|:-----------------------------------------------------------|:-------------|:---------------------------|
| `POST`  | `/api/catalog/model`                                          | Add an aircraft model to the catalog                       | US101, US202 | `201`, `400`, `409`, `500` |
| `PATCH` | `/api/catalog/model/{modelName}`                              | Update an aircraft model                                   | US201        | `200`, `404`, `409`, `500` |
| `GET`   | `/api/catalog/rankings?mode=`                                 | Top 5 models by assignments or flight hours                | US204        | `200`, `500`, `503`        |
| `GET`   | `/api/catalog/{modelName}`                                    | Get one aircraft model                                     | —            | `200`, `404`               |
| `POST`  | `/api/hangar/aircraft`                                        | Register a new aircraft in the hangar                      | US102        | `201`, `400`, `404`, `500` |
| `GET`   | `/api/hangar/aircraft/{registrationNumber}`                   | Get one aircraft                                           | US103        | `200`, `404`               |
| `GET`   | `/api/hangar/aircraft`                                        | List aircraft with optional filters and paging             | US104        | `200`, `400`               |
| `PATCH` | `/api/hangar/aircraft/{registrationNumber}`                   | Change aircraft availability                               | US105        | `200`, `400`, `404`, `409` |
| `GET`   | `/api/hangar/aircraft/{registrationNumber}/compatible-routes` | Routes compatible with the aircraft                        | US203        | `200`, `404`, `500`, `503` |
| `GET`   | `/api/hangar/aircraft/{registrationNumber}/status`            | Current availability of one aircraft                       | US205        | `200`, `404`               |
| `GET`   | `/api/hangar/analytics/aircraft-availability`                 | Registrations grouped by availability                      | US205        | `200`                      |
| `GET`   | `/api/hangar/analytics/status-summary`                        | Count of aircraft per availability                         | US205        | `200`                      |
| `GET`   | `/api/hangar/analytics/operational-hours`                     | Aircraft ordered by operational hours                      | US206        | `200`                      |
| `GET`   | `/api/hangar/analytics/fuel-efficiency/aircraft`              | Fuel consumption (L/km) per aircraft                       | US227        | `200`                      |
| `GET`   | `/api/hangar/analytics/fuel-efficiency/routes`                | Estimated fuel per route                                   | US227        | `200`, `500`, `503`        |
| `GET`   | `/api/hangar/analytics/fuel-efficiency`                       | Legacy combined fuel efficiency map                        | —            | `200`, `500`, `503`        |
| `GET`   | `/api/hangar/aircraft-features`                               | Aircraft having all requested features                     | —            | `200`, `400`               |
| `GET`   | `/api/hangar/view/utilization`                                | Thymeleaf utilization page (placeholder)                   | —            | `200`, `500`, `503`        |
| `GET`   | `/api/welcome`                                                | Landing message (not routed by the gateway)                | —            | `200`                      |
| `GET`   | `/api/v3/aircraft/{id}/state?at={instant}`                    | Reconstruct temporal aircraft state at an ISO-8601 instant | WP1 (SIDIS)  | `200`, `400`, `403`, `404` |

---

## 3. Endpoint Details

### 3.1. Add Aircraft Model

* **Endpoint:** `POST /api/catalog/model`
* **Consumes:** `application/json`
* **Validation annotations on request:**
  * `modelName`: `@NotBlank`
  * `manufacturer`: `@NotBlank`
  * `specs`: `@Valid` (no constraints inside `ModelSpecsRequest`)

#### Request Example

```json
{
  "modelName": "A330-900neo",
  "manufacturer": "Airbus",
  "modelImage": ["a330neo-1.jpg", "a330neo-2.jpg"],
  "specs": {
    "fuelCapacityLiters": 139090.0,
    "maximumRangeKm": 13334.0,
    "cruisingSpeedKph": 871.0,
    "standardSeatingCapacity": 287
  }
}
```

#### Successful Response (`201 Created`)

Empty body.

Notes:

* `AddModelUseCase` looks the `modelName` up in PostgreSQL first: an existing model → `409` (`DomainException`, `"Aircraft Model already exists!"`), and the stored model is not changed.
* If `specs` is omitted, the controller throws `IllegalArgumentException` (`"Object 'specs' is mandatory in the request body."`) → `400`.
* `fuelCapacityLiters`, `maximumRangeKm`, and `cruisingSpeedKph` are `nullable = false` columns; missing values fail at persistence (`500`).

---

### 3.2. Update Aircraft Model

* **Endpoint:** `PATCH /api/catalog/model/{modelName}`
* **Description:** Adds new images (without duplicates), changes manufacturer, and changes any non-null spec field.

#### Request Example

```json
{
  "modelName": "A320neo",
  "modelImage": ["a320neo-cabin.jpg"],
  "manufacturer": "Airbus",
  "specs": {
    "fuelCapacityLiters": 80000.0,
    "maximumRangeKm": 6500.0,
    "cruisingSpeedKph": null,
    "standardSeatingCapacity": null
  }
}
```

#### Successful Response (`200 OK`)

Empty body.

Validations:

1. Path `modelName` must equal body `modelName` → otherwise `409` (`"Non matching info"`).
2. At least one of `modelImage`, `manufacturer`, `specs` must be present → otherwise `409` (`"Bad request"`).
3. Model must exist → otherwise `404`.

`specs` is optional: when it is omitted, only `modelImage` and/or `manufacturer` are changed.

---

### 3.2.0. Get Aircraft Model

* **Endpoint:** `GET /api/catalog/{modelName}`
* **Description:** Returns the model with its specs. Added for `flight-service`, because `GET /api/hangar/aircraft/{registrationNumber}` only returns the model name.
* **Errors:** unknown model → `404` (`"Model does not exist in catalog"`).

#### Response Example (`200 OK`)

```json
{
  "modelName": "A320neo",
  "modelImage": ["a320neo-1.jpg", "a320neo-2.jpg", "a320neo-cockpit.jpg"],
  "manufacturer": "Airbus",
  "specs": {
    "fuelCapacityLiters": 79000.0,
    "maximumRangeKm": 6300.0,
    "cruisingSpeedKph": 828.0,
    "standardSeatingCapacity": 180
  }
}
```

---

### 3.2.1. Model Rankings (US204)

* **Endpoint:** `GET /api/catalog/rankings?mode={assignments|flight-hours}`
* **Description:** Returns the top 5 models, ordered descending.
  * `assignments`: loads all flights from `flight-service` through `FlightSearchService`, counts flights per aircraft registration, and sums the counts per model.
  * `flight-hours`: sums `totalFlightHours` of the hangar aircraft per model (local data only).
  * Any other `mode` value returns an empty list.

#### Response Example (`200 OK`, `mode=flight-hours`)

```json
[
  {
    "modelName": "737-800",
    "modelImage": ["b737-800-front.jpg", "b737-800-side.jpg", "b737-800-cabin.jpg"],
    "manufacturer": "Boeing",
    "specs": {
      "fuelCapacityLiters": 70500.0,
      "maximumRangeKm": 5436.0,
      "cruisingSpeedKph": 842.0,
      "standardSeatingCapacity": 189
    }
  }
]
```

Notes:

* `mode` is a required `@RequestParam`; omitting it raises `MissingServletRequestParameterException`, which falls into the generic handler (`500`).
* `mode=assignments` calls `GET /api/flights` on `flight-service` and counts flights per aircraft registration (mapped from `aircraftRegistrationNumber` through `@JsonAlias`). If `flight-service` remains unavailable after one retry, the request returns `503`.

---

### 3.3. Register Aircraft

* **Endpoint:** `POST /api/hangar/aircraft`
* **Consumes:** `application/json`

#### Request Example

```json
{
  "registrationNumber": "CS-TTP",
  "modelName": "A320neo",
  "manufacturingDate": "2021-06-15",
  "totalOperationalHours": 5000.0,
  "totalFlightHours": 4200.0,
  "availability": "AVAILABLE"
}
```

#### Successful Response (`201 Created`)

Empty body.

Execution steps:

1. Look up model by `modelName` in the catalog → `404` if missing.
2. Build a new `Aircraft` (initial status `INACTIVE`, `meanRange = 0.0`) and persist it through `AddAircraftUseCase` (`aircraft.event.created`).
3. Apply `availability` through `AircraftLifeCycleUpdaterService` (`aircraft.event.updated`).

`availability` is parsed before step 1, so an invalid value fails before anything is saved. The two steps are separate transactions: if step 3 fails (for example an availability transition that is not allowed), the aircraft stays saved as `INACTIVE`.

Notes:

* `availability` accepts `AVAILABLE`, `MAINTENANCE`, `INACTIVE`. `IN_FLIGHT` or an unknown value returns `400`.
* There is no explicit duplicate check for `registrationNumber`; a duplicate fails at persistence (`500`).

---

### 3.4. Get Aircraft

* **Endpoint:** `GET /api/hangar/aircraft/{registrationNumber}`

#### Response Example (`200 OK`)

```json
{
  "registrationNumber": "D-ABXA",
  "modelName": "737-800",
  "status": "AVAILABLE",
  "manufacturingDate": "2016-02-18",
  "totalOperationalHours": 18500.0,
  "totalFlightHours": 14200.0,
  "meanRange": 0.0,
  "features": ["Wi-Fi"]
}
```

When the aircraft is not in the local database, the controller asks the other registered instances of `aircraft-service` through `PeerForwarder` before answering `404` (`"Resource not found in any instance"`); see `domain-and-resilience.md`, section 6.

This endpoint is also consumed by `flight-service` (flight scheduling), `route-service` and `maintenance-service` (record creation and filtering). All of them call it with their own Keycloak service token (role `SERVICE`, accepted on this endpoint).

---

### 3.5. List Aircraft with Filtering

* **Endpoint:** `GET /api/hangar/aircraft`
* **Query parameters (all optional):**
  * `model`: exact model name.
  * `status`: availability (case-insensitive).
  * `manufacturingDate`: ISO date (`yyyy-MM-dd`).
  * `page` (default `0`), `size` (default `10`).

#### Response Example (`200 OK`)

```json
[
  {
    "registrationNumber": "F-HXKA",
    "modelName": "A320neo",
    "status": "MAINTENANCE",
    "manufacturingDate": "2020-09-05",
    "totalOperationalHours": 8200.0,
    "totalFlightHours": 6100.0,
    "meanRange": 0.0,
    "features": ["Wi-Fi", "In-flight Entertainment"]
  }
]
```

Notes:

* `AircraftSearchService` loads every `AircraftRedis` and filters in memory (model name, status, manufacturing date), then cuts the requested page.
* The response is the page content only (a JSON array), without paging metadata.
* An unknown `status` value raises `IllegalArgumentException` → `400`.

---

### 3.6. Change Aircraft Availability

* **Endpoint:** `PATCH /api/hangar/aircraft/{registrationNumber}`

#### Request Example

```json
{
  "registrationNumber": "D-ABXA",
  "availability": "MAINTENANCE"
}
```

#### Successful Response (`200 OK`)

Empty body.

Validations:

1. Path and body `registrationNumber` must match → otherwise `409`.
2. Aircraft must exist → otherwise `404`.
3. Allowed transitions: `AVAILABLE`, `MAINTENANCE`, `INACTIVE`. `IN_FLIGHT` → `400` (`"Unsupported status transition"`).

---

### 3.7. Compatible Routes

* **Endpoint:** `GET /api/hangar/aircraft/{registrationNumber}/compatible-routes`
* **Description:** Loads all routes from `route-service` and keeps those where `route.capacity <= aircraftCapacity` and `route.distanceKm <= aircraftRange`.

#### Response Example (`200 OK`)

```json
[
  {
    "routeId": 101,
    "routeName": "OPO-LIS",
    "originAirportIata": null,
    "destinationAirportIata": null,
    "distanceKm": 274.0,
    "routeRequirements": {
      "requiredCapacity": 150
    }
  }
]
```

Notes:

* Capacity comes from the aircraft `SeatingPack`, or falls back to the model `standardSeatingCapacity`.
* Route capacity is read from `routeRequirements.requiredCapacity` (`RouteClientDTO.capacity()`), which now matches `route-service`'s response.
* Range is the aircraft's `meanRange` when it is greater than `0`, otherwise the model's `maximumRange` (so new aircraft, with `meanRange = 0.0`, use the model range).
* `originAirportIata` and `destinationAirportIata` are always `null`, because `route-service` returns `originIataCode` and `destinationIataCode`.

---

### 3.8. Aircraft Status

* **Endpoint:** `GET /api/hangar/aircraft/{registrationNumber}/status`

#### Response Example (`200 OK`)

```json
{
  "status": "AVAILABLE",
  "timestamp": "2026-10-25T14:32:00Z"
}
```

The timestamp is `Instant.now()` truncated to minutes.

---

### 3.9. Availability Analytics

* **Endpoint:** `GET /api/hangar/analytics/aircraft-availability`

#### Response Example (`200 OK`)

```json
{
  "AVAILABLE": ["D-ABXA"],
  "IN_FLIGHT": ["PR-EMJ"],
  "MAINTENANCE": ["F-HXKA"],
  "INACTIVE": ["CS-TUA", "G-X321", "N789DL", "TEST-001", "TEST-002", "TEST-003"]
}
```

* **Endpoint:** `GET /api/hangar/analytics/status-summary`
* **Description:** Reads every aircraft from Redis and counts them per availability (every status appears, `0` when none).

#### Response Example (`200 OK`)

```json
{
  "AVAILABLE": 1,
  "IN_FLIGHT": 1,
  "MAINTENANCE": 1,
  "INACTIVE": 6
}
```

---

### 3.10. Operational Hours

* **Endpoint:** `GET /api/hangar/analytics/operational-hours`
* **Query parameters:** `page` (default `0`), `size` (default `5`).
* **Description:** Page of aircraft sorted descending by `totalOperationalHours`.

#### Response Example (`200 OK`)

```json
{
  "D-ABXA": 18500.0,
  "CS-TUA": 12500.0,
  "F-HXKA": 8200.0,
  "N789DL": 6000.0,
  "G-X321": 5400.0
}
```

---

### 3.11. Fuel Efficiency per Aircraft (US227)

* **Endpoint:** `GET /api/hangar/analytics/fuel-efficiency/aircraft`
* **Description:** `fuelConsumptionLitPerKm = fuelCapacityLiters / maximumRangeKm` (rounded to 2 decimals), sorted ascending.

#### Response Example (`200 OK`)

```json
[
  {
    "registrationNumber": "PR-EMJ",
    "modelName": "E195-E2",
    "fuelCapacityLiters": 61500.0,
    "maxRangeKm": 4815.0,
    "fuelConsumptionLitPerKm": 12.77
  }
]
```

---

### 3.12. Fuel Efficiency per Route (US227)

* **Endpoint:** `GET /api/hangar/analytics/fuel-efficiency/routes`
* **Description:** Loads all flights from `flight-service`, groups by `routeId`, averages the L/km of the aircraft that flew each route, and multiplies by route `distanceKm` from `route-service`.

#### Response Example (`200 OK`)

```json
[
  {
    "routeId": 101,
    "routeName": "OPO-LIS",
    "originIata": null,
    "destinationIata": null,
    "distanceKm": 274.0,
    "avgFuelConsumptionLitPerKm": 12.97,
    "estimatedFuelLiters": 3553.78
  }
]
```

Note:

* Depends on `GET /api/flights` in `flight-service` and a gRPC route lookup in `route-service`. If either remains unavailable after one retry, the request returns `503`.
* The L/km is taken from each aircraft's model specs (`fuelCapacityLiters / maximumRangeKm`); aircraft that are not in this service count as `0.0` in the average.
* `originIata` and `destinationIata` are always `null` (see `domain-and-resilience.md`, section 4).

---

### 3.13. Other Endpoints

* `GET /api/hangar/analytics/fuel-efficiency`: legacy map mixing per-aircraft L/km and `"Flight {id}:"` entries; `page`/`size` are accepted but not used. For every flight from `GET /api/flights` it divides by `flight.range()`, which `flight-service` never returns (`null`), so the endpoint ends in `500` as soon as there is at least one flight.
* `GET /api/hangar/aircraft-features`: GET with a JSON body `{"features": ["Wi-Fi"]}`; an empty or missing list throws `IllegalArgumentException` (`"Feature list cannot be empty!"`) → `400`.
* `GET /api/hangar/view/utilization`: `CalculationsService` calls `GET /api/flights/aircraft/{registration}` on `flight-service` for every aircraft and builds 12 months of utilization (`flightHours / hoursInMonth × 100`, rounded to 2 decimals). The `utilization.html` template is a placeholder ("in progress") that does not render `utilizationData`. `departure` is now mapped from `scheduledDeparture`, but `flight-service` does not return `flightHours`, so every flight is skipped and every rate is `0.0`. If the flight lookup times out or the service remains unavailable, the request returns `503`.

---

### 3.14. Temporal State Query (API v3)

* **Endpoint:** `GET /api/v3/aircraft/{id}/state`
* **Description:** Reconstructs the exact historical state of an aircraft at a given point in time ("time travel") directly from the Event Store, bypassing the Redis read model (which only holds the latest projected state).
* **Roles allowed (`@PreAuthorize`):** `ADMIN`, `ATCC`, `BACKOFFICE`, `MAINTENANCE_SUPERVISOR`, `MAINTENANCE_TECHNICIAN`, `FLIGHT_PLANNER`, `MAINTENANCE_ENGINEER`, `AUDITOR`
* **Path parameters:**
  * `id`: aircraft registration number (e.g., `D-ABXA`).
* **Query parameters:**
  * `at` (required): ISO-8601 instant in UTC (e.g., `2026-12-04T17:45:00Z`).

#### Response Example (`200 OK`)

```json
{
  "registrationNumber": "D-ABXA",
  "version": 12,
  "model": {
    "modelName": "737-800",
    "manufacturer": "Boeing",
    "modelImage": ["b737-800-front.jpg"],
    "aircraftModelSpecs": {
      "fuelCapacityLiters": 70500.0,
      "maximumRangeKm": 5436.0,
      "cruisingSpeedKph": 842.0,
      "standardSeatingCapacity": 189
    }
  },
  "status": "AVAILABLE",
  "manufacturingDate": "2016-02-18",
  "totalOperationalHours": 18500.0,
  "totalFlightHours": 14200.0,
  "meanRange": 0.0,
  "features": ["Wi-Fi"],
  "seatingPack": null,
  "components": [],
  "certifications": []
}
```

#### Notes:
* **Snapshot + Replay reconstruction:** EventStoreImpl.loadAt(...) queries aircraft_snapshots for the latest snapshot created at or before at (snapshots are recorded automatically every $N = 11$ events, following $5 + (6 \bmod 7)$) and replays only the subsequent events from aircraft_events up to at. If no snapshot exists prior to at, the stream is replayed from version 1. AircraftEventUpcaster is applied in memory to every replayed event.
* **Errors:** 
  * Missing or malformed at parameter → `400 Bad Request` (`ErrorDetails`).
  * Missing or invalid Keycloak JWT → `401 Unauthorized`.
  * Role not allowed → `403 Forbidden` (`ErrorDetails`, `"Access Denied"`).
  * Unknown aircraft or at earlier than the `AircraftRegistered` event timestamp → `404 Not Found` (`ResourceNotFoundException`).

---

## 4. Error Handling (`GlobalExceptionHandler`)

Error payload model: `ErrorDetails`

```json
{
  "timestamp": "2026-10-25T12:00:00",
  "status": 404,
  "error": "Not Found",
  "message": "Aircraft does not exist in hangar",
  "path": "/api/hangar/aircraft/XX-0000",
  "validationErrors": null
}
```

### Exception to HTTP Mapping (current code)

| Exception Class | HTTP Status |
| :--- | :--- |
| `ResourceNotFoundException` | `404 Not Found` |
| `MethodArgumentNotValidException` | `400 Bad Request` |
| `HttpMessageNotReadableException` | `400 Bad Request` |
| `IllegalArgumentException` | `400 Bad Request` |
| `DomainException` | `409 Conflict` |
| `ObjectOptimisticLockingFailureException` | `409 Conflict` (`"The record was modified by another user."`) |
| `IllegalStateException` | `409 Conflict` |
| Dependency timeout or outage, full bulkhead or open circuit | `503 Service Unavailable` (`ErrorDetails`) |
| `Exception` | `500 Internal Server Error` |

Notes:

* Resilience4j retries transient read failures once. A persistent downstream `5xx` or gRPC outage maps to `503`.
* `401` responses come from Spring Security (empty body), not as `ErrorDetails`; `403` for a denied role is an `ErrorDetails` payload (`Access Denied`).

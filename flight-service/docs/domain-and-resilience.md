# Flight Operations Service — Domain and Resilience (As Implemented)

## 1. Domain Model

The service has a single aggregate, **Flight**. Aircraft, routes and airports are not stored here: a flight keeps the aircraft registration and a copy of the route data.

### 1.1. `Flight` (table `company_flights`)

* `flightId`: generated identifier (`IDENTITY`).
* `version`: optimistic locking field (`@Version`).
* `routeId`: embedded `RouteReference` (`routeId`, `originIata`, `destinationIata`, `routeName`); equality is by `routeId`.
* `aircraftRegistrationNumber`: embedded `AircraftReference` (column `aircraft_registration`).
* `flightStatus`: enum `FlightStatus` (`DELAYED`, `SCHEDULED`, `DEPARTED`, `CANCELED`, `ARRIVED`, `IN_PROGRESS`).
* `scheduledDeparture`, `scheduledArrival` (required).
* `timeOfDeparture`, `timeOfArrival` (set by `startFlight()` / `completeFlight()`).

Aggregate behavior in `Flight`:

* New flights start as `SCHEDULED`.
* `startFlight()`: only from `SCHEDULED` → `IN_PROGRESS`.
* `completeFlight()`: only from `IN_PROGRESS` → `ARRIVED`.
* `cancelFlight()`: any status except `ARRIVED` → `CANCELED`.
* `updateAircraft(...)`, `changeRoute(...)`: rejected for `ARRIVED` flights.
* `getFlightHours()`: real duration for `ARRIVED` flights (scheduled duration if the real one is under 10 minutes), otherwise `null`.

None of these methods is called by an endpoint, so every flight created through the API stays `SCHEDULED`. `DELAYED` and `DEPARTED` are never set.

## 2. Scheduling Rules

Scheduling is triggered by `POST /api/flights/scheduled`:

1. `FlightController` loads the aircraft and its model through `AircraftSearchService`.
2. `FlightService.scheduleFlight(...)` loads the route and both airports, runs `validateFlightSchedule(...)`, patches the route usage in `route-service`, and saves the new `Flight`.

Rules in `validateFlightSchedule(...)` (all `DomainException` → `409`):

* Aircraft must exist.
* `scheduledArrival` must be after `scheduledDeparture`.
* Route status must be `ACTIVE`.
* Origin and destination airports must be `OPERATIONAL`.
* Aircraft status must be `AVAILABLE`.
* Aircraft range (`meanRange` if greater than `0`, otherwise the model's `maximumRangeKm`) must be at least the required range (`routeRequirements.requiredRange`, otherwise `distanceKm`). No range at all → `"Aircraft range information is unavailable"`.
* Model `standardSeatingCapacity` must be at least `routeRequirements.requiredCapacity`, when the route defines it.
* No stored flight of the same aircraft may overlap the new interval (any status).

## 3. Use Cases

| Use Case / Service | Responsibility | User Story |
| :--- | :--- | :--- |
| `FlightService` (`@UseCase`, renamed from `RouteService`) | Scheduling orchestration, validation, route usage update; saves to PostgreSQL and publishes the change | US212 |
| `AircraftSearchService` | Aircraft and model lookup in `aircraft-service` (also has unused filtering and ranking helpers) | US212 |
| `FlightQueryService` | All flights, flights by aircraft, flights by aircraft in a time window, route utilization report; reads Redis (replaces `FlightSearchService` and `FlightUtilizationReportService`) | US213, US229 |

`UseCaseLoggingAdvice` uses the pointcut `within(com.sidis.flightservice.UseCase)`, which matches the `UseCase` annotation type itself rather than classes annotated with it (`@within(...)`), so no use case calls are logged.

## 4. External Integrations

Synchronous `RestClient` integrations (all built from the shared `@LoadBalanced` builder of `GlobalRestClientConfig`, with 900 ms connect and read timeouts and `ServiceTokenInterceptor`):

| Client | Downstream Call | Used By | Error Handling |
| :--- | :--- | :--- | :--- |
| `AircraftRestClientService.findAircraftByRegistration` | `aircraft-service` `GET /api/hangar/aircraft/{registrationNumber}` | Scheduling | `404` → empty → `409` |
| `AircraftRestClientService.findAircraftModel` | `aircraft-service` `GET /api/catalog/{modelName}` | Scheduling | any `4xx` → empty → `409` |
| `RouteRestClientService.findByRouteId` | `route-service` `GET /api/routes/{routeId}` | Scheduling | any `4xx` → `DomainException("Route does not exist or invalid state")` → `409` |
| `RouteRestClientService.update` | `route-service` `PATCH /api/routes/{routeId}` | Scheduling | any `4xx` → `DomainException(<status text>)` → `409` |
| `AirportRestClientService.findAirportByIataCode` | `airport-service` `GET /api/airports/{iataCode}` | Scheduling | any `4xx` → `DomainException("Airport does not exist")` |

Declared but not called by any endpoint: `AircraftRestClientService.findAll()` (`GET /api/hangar/aircraft`) and `countByStatus(...)` (`GET /api/hangar/analytics/status-summary`); `RouteRestClientService.getRoutes()`, `getRoutesFromAirport(...)` and the origin/destination search.

The unused route client methods also turn any `4xx` into `DomainException(<status text>)`. A downstream `5xx` or timeout after the allowed attempts returns `503`.

`ServiceTokenInterceptor` adds `Authorization: Bearer <service token>` to every outgoing call. The token comes from `ServiceTokenProvider` (Client Credentials on the confidential client `flight-service`, cached until it expires) and has role `SERVICE` and audiences `airport-service`, `route-service` and `aircraft-service`. A request that already has an `Authorization` header (only `PeerForwarder`, which relays the user's token to another flight instance) keeps it. See [`ADR-006`](../../docs/architecture/decisions/ADR-006-user-token-vs-service-token.md).

Contract notes:

* `AircraftClientDTO` reads `registrationNumber`, `modelName`, `status`, `manufacturingDate`, `totalFlightHours`, `meanRange`, `features`; `seatingPackDTO` is not returned by `aircraft-service` and stays `null`.
* `AircraftModelDTO` reads `modelName`, `manufacturer` and `specs` from `GET /api/catalog/{modelName}`.
* The route `PATCH` resends the current destination, flight time and status together with the new history, so `route-service` validates the destination airport again.

Inbound consumers of this service (over `http://flight-service` with their own service token, role `SERVICE`):

* `aircraft-service` → `GET /api/flights` (rankings, fuel per route) and `GET /api/flights/aircraft/{registration}` (utilization view). It expects `range` and `flightHours`, which this service does not return.

## 5. Analytics

* **Route utilization:** all flights grouped by `RouteReference` (`routeId`), counted, and sorted by count descending then route name ascending.

## 6. Resilience and Concurrency

Optimistic locking:

* Implemented with `@Version` on `Flight.version`.

Exception handling:

* Centralized by `GlobalExceptionHandler`.
* `DomainException`, `ObjectOptimisticLockingFailureException` and `IllegalStateException` map to `409 Conflict`.
* Bean validation, malformed JSON, and `IllegalArgumentException` map to `400 Bad Request`.
* `ResourceNotFoundException` maps to `404 Not Found`; it is only thrown by the unused `PeerForwarder`.
* Unhandled exceptions map to `500 Internal Server Error`.

Outgoing calls:

* [Resilience4j](../../docs/architecture/decisions/ADR-013-circuit-breakers.md) protects `routeRest`, `aircraftRest`, `airportRest`.
* A [semaphore bulkhead](../../docs/architecture/decisions/ADR-016-timeout-bulkhead-fallback.md) limits concurrency per destination and protocol. A full bulkhead rejects the attempt immediately. The circuit ignores this local rejection. Both a full bulkhead and an open circuit return `503` with `ErrorDetails` immediately. The same response applies if a dependency times out or remains unavailable after the allowed attempts.
* `GlobalRestClientConfig` sets 900 ms connect and read timeouts.
* [Resilience4j Retry](../../docs/architecture/decisions/ADR-015-retry-backoff-jitter.md) retries REST reads once after a transient failure. The default backoff starts at 1 s with ±20% jitter. `RouteRestClientService.update` sends the `PATCH` at most once to avoid repeating a write.
* If a route or aircraft lookup fails before T1 of the SFO Saga, the orchestrator creates neither a pending flight nor a Saga. It sends no commands.
* `PeerForwarder` (forward a GET to other instances of a service) exists but is not used.

Current gaps:

* Scheduling is not atomic across services: the route usage is incremented before the flight is saved, and it is not rolled back if the save fails.

Security:

* `FlightSecurityConfig` defines a stateless `SecurityFilterChain` (CSRF, form login and HTTP Basic disabled) as an OAuth2 resource server, with `@EnableMethodSecurity`. Public: `/actuator/health`, `/actuator/info`, `/actuator/prometheus`, OpenAPI paths and `/error`; everything else needs a valid JWT.
* `JwtDecoderConfig` validates the token locally: RS256 signature with the realm JWKS (`aisafe.security.jwk-set-uri`, fetched once and cached), `exp`/`nbf`, `iss` = `aisafe.security.issuer-uri` and `aud` containing `flight-service`. Any failure → `401`.
* `KeycloakJwtConverter` maps `realm_access.roles` to `ROLE_<role>` and uses `preferred_username` as the principal name.
* `@PreAuthorize` roles (see `README.md`, section 2.1) are checked; a denied rule raises `AccessDeniedException`, mapped to `403` by `GlobalExceptionHandler`.
* `PrincipalPropagation` adds the authenticated user to every message published with the auto-configured `RabbitTemplate` (header `x-principal`), for the Saga consumers (#51) and the event store.

## 7. Bootstrap

`Bootstrap` (`ApplicationRunner`) seeds 6 `SCHEDULED` flights when the table is empty:

| Flight | Route (id, name) | Aircraft | Departure → Arrival |
| :--- | :--- | :--- | :--- |
| 1 | 1, `Porto-Lisbon` (`OPO`→`LIS`) | `CS-TUA` | 2026-06-15 08:00 → 09:00 |
| 2 | 1, `Porto-Lisbon` | `D-ABXA` | 2026-06-15 10:30 → 12:00 |
| 3 | 2, `Lisbon-Madrid` (`LIS`→`MAD`) | `F-HXKA` | 2026-06-15 14:00 → 15:20 |
| 4 | 3, `Madrid-Paris` (`MAD`→`CDG`) | `F-HXKA` | 2026-06-16 09:15 → 11:20 |
| 5 | 4, `Paris-London` (`CDG`→`LHR`) | `CS-TUA` | 2026-06-16 13:00 → 14:15 |
| 6 | 3, `Madrid-Paris` | `N789DL` | 2026-06-17 11:00 → 13:40 |

Route ids 1–4 match the first four routes seeded by `route-service` (same airport pairs, different names), and the registrations exist in `aircraft-service`. The seed does not call other services, so their route usage counters are not updated.

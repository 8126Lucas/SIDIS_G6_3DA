# Route Service — Domain and Resilience (As Implemented)

## 1. Domain Model

The service has a single aggregate, **Route**, with embedded value objects. Airports are not entities here: each route stores a copy of the airport data (`AirportReference`).

### 1.1. `Route` (table `company_routes`)

* `routeId`: generated identifier (sequence `company_routes_seq`, starting at `1`).
* `version`: optimistic locking field (`@Version`).
* `routeName`: required; uniqueness is checked on creation only (not a database constraint).
* `status`: enum `RouteStatus` (`ACTIVE`, `INACTIVE`, `ARCHIVED`), required.
* `type`: enum `RouteType` (`DIRECT`, `SCALED`), required.
* `originAirport` / `destinationAirport`: embedded `AirportReference` with columns prefixed `origin_*` / `destination_*`.
* `routeHistory`: embedded `RouteHistory`.
* `estimatedFlightTimeHours`: required.
* `distanceKm`: required.
* `routeRequirements`: embedded `RouteRequirements`.

### 1.2. Value Objects

* `AirportReference`: `iataCode` (3 chars) and an optional embedded `AirportLocation`. Equality is by `iataCode`.
* `AirportLocation`: `city`, `country`, `timezone`, `region`, `latitude`, `longitude`.
* `RouteHistory`: `routeBegin` (required), `routeFinish`, `routeUsage`.
* `RouteRequirements`: `requiredRange`, `requiredCapacity`.

Aggregate behavior in `Route`:

* `activateRoute()`, `suspendRoute()`, `retireRoute()`: status transitions (section 2).
* `updateEstimatedFlightTime(...)`: must be positive (`IllegalArgumentException`).
* `changeDestination(...)`: not `null` and different from origin (`IllegalArgumentException`).
* `updateRouteHistory(...)`: replaces the whole `RouteHistory` when it is not `null` (used by `PATCH /api/routes/{routeId}`).
* `updateRoute(...)`, `changeRouteRange(...)`: exist but are not used.

`AirportReference` rejects an IATA code that is `null` or not 3 characters long (`IllegalArgumentException`).

The 8-argument constructor (used by `RouteService.createRoute` and part of `Bootstrap`) sets `distanceKm = 1.0`.

## 2. Lifecycle Rules

New routes start as `ACTIVE` with `routeBegin = today` and `routeUsage = 0`.

Transitions applied by `RouteService.updateRoute(...)`:

| Requested Status | Domain Method | Rule in Current Code |
| :--- | :--- | :--- |
| `ACTIVE` | `activateRoute()` | Rejected when current status is `INACTIVE` (`IllegalStateException`, message `"Retired routes cannot be activated"`) |
| `INACTIVE` | `suspendRoute()` | Rejected when current status is `ARCHIVED` (`IllegalStateException`) |
| `ARCHIVED` | `retireRoute()` + `routeHistory.endRoute(today)` | Always allowed |

Consequences of the current rules:

* A suspended (`INACTIVE`) route cannot be reactivated, while an `ARCHIVED` route can go back to `ACTIVE` (the guard checks `INACTIVE` although the message refers to retired routes).
* Rejected transitions (`IllegalStateException`) return `409`.

## 3. Use Cases

| Use Case / Service | Responsibility | User Story |
| :--- | :--- | :--- |
| `RouteService.createRoute(...)` | Validate and create a route using `airport-service` data | — |
| `RouteService.updateRoute(...)` | Change destination, flight time, status, history | — |
| `RouteQueryService.getRouteDetails(...)` / `getRouteHistory(...)` | Lookup by id (Redis) | — |
| `RouteQueryService.searchRoutes(...)` | Search by origin/destination (Redis) | — |
| `RouteQueryService.getRoutesFromAirport(...)` | Routes by origin airport | — |
| `RouteQueryService.listActiveRoutes(...)` | Active routes sorted by usage or distance | — |
| `RouteQueryService.searchAlternativeRoutes(...)` | Active routes for the same origin/destination pair | — |
| `RouteQueryService.calculateTotalRouteDistance()` | Sum of `distanceKm` | — |
| `RouteExportService` (`@UseCase`) | GeoJSON and KML export | US228 |
| `RouteQueryService` | Lookups, history, search, active routes, total distance, alternatives and compatible routes, read from Redis (replaces `RouteSearchService`) | — |



## 4. External Integrations

Synchronous `RestClient` integrations (all built from the shared `@LoadBalanced` builder of `GlobalRestClientConfig`, with 900 ms connect and read timeouts and `ServiceTokenInterceptor`):

* `airport-service` (`AirportRestClientService`, base URL `http://airport-service`)
  * `GET /api/airports/{iataCode}` (route creation and destination change)
* `aircraft-service` (`AircraftRestClientService`, base URL `http://aircraft-service`)
  * `GET /api/hangar/aircraft`, `GET /api/hangar/aircraft/{registrationNumber}` — declared, but the client is not injected anywhere.
* `flight-service` (`FlightRestClientService`, base URL `http://flight-service`)
  * The class has no methods and is not injected anywhere.

`ServiceTokenInterceptor` adds `Authorization: Bearer <service token>` to every outgoing call; the token comes from `ServiceTokenProvider` (Client Credentials on this service's confidential client, cached until it expires, role `SERVICE`). A request that already has an `Authorization` header (`PeerForwarder`) keeps it. See [`ADR-006`](../../docs/architecture/decisions/ADR-006-user-token-vs-service-token.md).

Contract notes:

* `AirportClientDTO` maps `airport-service`'s `location` to `airportLocation` (`@JsonProperty`), so routes get the airport coordinates. `airportRunways` and `version` do not match the response and stay `null`; they are not used.
* Any `4xx` from `airport-service` (for example `409` for a missing airport) is caught and rethrown as `DomainException("Airport does not exist")` → `409`.
* `AircraftClientDTO` now reads `modelName`; `RouteQueryService.findCompatibleRoutes(...)` takes the model specs as a separate argument. Neither is used by an endpoint.

Inbound consumers of this service (over `http://route-service` with their own service token, role `SERVICE`):

* `aircraft-service` → `GET /api/routes`, `GET /api/routes/{routeId}`, and `GET /api/routes/aircraft/{registration}` (the last one is not exposed here).
* `airport-service` → `GET /api/routes` (it still declares `GET /api/routes/from/{iataCode}`, but no longer calls it).
* `flight-service` → `GET /api/routes/{routeId}` and `PATCH /api/routes/{routeId}` when scheduling a flight; `GET /api/routes` and `GET /api/routes/from/{iataCode}` are declared but not used.

## 5. Analytics and Export

* **Active routes:** `findByStatus(ACTIVE, sort)` by `distanceKm` ascending or `routeHistory.routeUsage` descending. `routeUsage` changes only when a client sends a new `history` (as `flight-service` does after scheduling).
* **Total distance:** sum of `distanceKm` of all routes, of any status.
* **Same-pair routes:** active routes with identical origin and destination; no multi-leg search.
* **GeoJSON / KML export (US228):** hand-built strings from all routes; requires `AirportLocation` with coordinates on both airports (GeoJSON: `IllegalStateException` → `409` otherwise; KML: `NullPointerException` → `500`); KML text is wrapped in `CDATA`, GeoJSON values are not escaped.

## 6. Resilience and Concurrency

Optimistic locking:

* Implemented with `@Version` on `Route.version`.
* A concurrent update fails with `ObjectOptimisticLockingFailureException` → `409`.

Exception handling:

* Centralized by `GlobalExceptionHandler`.
* `DomainException` maps to `409 Conflict`; it is used for validation failures, duplicates, non-operational or missing airports, and missing routes.
* `ObjectOptimisticLockingFailureException` and `IllegalStateException` (rejected status transitions, GeoJSON export without coordinates) map to `409 Conflict`.
* Malformed JSON (including unknown enum values) and `IllegalArgumentException` map to `400 Bad Request`.
* `ResourceNotFoundException` maps to `404 Not Found`; it is only thrown by the unused `PeerForwarder`.
* Unhandled exceptions map to `500 Internal Server Error`.

Outgoing calls:

* [Resilience4j](../../docs/architecture/decisions/ADR-013-circuit-breakers.md) protects `airportRest`, `aircraftRest`.
* A [semaphore bulkhead](../../docs/architecture/decisions/ADR-016-timeout-bulkhead-fallback.md) limits concurrency per destination and protocol. A full bulkhead rejects the attempt immediately. The circuit ignores this local rejection. Both a full bulkhead and an open circuit return `503` with `ErrorDetails` immediately. The same response applies if a dependency times out or remains unavailable after the allowed attempts.
* `GlobalRestClientConfig` sets 900 ms connect and read timeouts.
* [Resilience4j Retry](../../docs/architecture/decisions/ADR-015-retry-backoff-jitter.md) retries REST reads once after a transient failure. The default backoff starts at 1 s with ±20% jitter.

Current gaps:

* Missing resources return `409` instead of `404`.
* No Bean Validation (`spring-boot-starter-validation` is not a dependency).
* `UseCaseLoggingAdvice` uses the pointcut `within(com.sidis.routeservice.UseCase)`, which matches the `UseCase` annotation type itself rather than classes annotated with it, so no use case calls are logged.

Security:

`RouteSecurityConfig` makes the service an OAuth2 resource server (WP4, #58; decisions in [`ADR-005`](../../docs/architecture/decisions/ADR-005-keycloak-replaces-auth-service.md) and [`ADR-006`](../../docs/architecture/decisions/ADR-006-user-token-vs-service-token.md)):

* CSRF, form login and HTTP Basic are disabled; sessions are `STATELESS`; `@EnableMethodSecurity` is on.
* Public: `/actuator/health`, `/actuator/info`, `/actuator/prometheus`, the OpenAPI paths (`/api/docs/**`, `/api/swagger-ui/**`, `/swagger-ui/**`, `/v3/api-docs/**`) and `/error`. Every other request needs a valid JWT, also on direct calls to the service port.
* `JwtDecoderConfig` validates the token locally: RS256 signature with the realm JWKS (`aisafe.security.jwk-set-uri`, fetched on first use and cached), `exp`/`nbf`, `iss` = `aisafe.security.issuer-uri` and `aud` containing `route-service`. Any failure → `401` (empty body, `WWW-Authenticate: Bearer`).
* `KeycloakJwtConverter` maps `realm_access.roles` to `ROLE_<role>` and uses `preferred_username` as the principal name.
* The `@PreAuthorize` rules (roles per endpoint: `README.md`, section 2.1) are enforced; a denied rule → `403` (`ErrorDetails`, `Access Denied`, mapped by `GlobalExceptionHandler`).
* Calls to other services use `ServiceTokenInterceptor`: the service token of the confidential client `route-service` (Client Credentials via `ServiceTokenProvider`, cached until it expires, role `SERVICE`). `PeerForwarder` relays the caller's own token to the other instance.

Responsibilities split with the API Gateway:

* The gateway validates signature, issuer and expiry (`401`) and forwards the `Authorization` header unchanged; it adds no headers.
* `route-service` validates the token again, including the audience, and checks the role.

## 7. Bootstrap

`Bootstrap` (`ApplicationRunner`) seeds data when the route table is empty. The five airports (`OPO`, `LIS`, `MAD`, `CDG`, `LHR`) are created with their city, coordinates, region, timezone and country, so the seeded routes can be exported.

* 4 test routes (`TEST ROUTE 1` to `4`): `OPO`→`LIS`, `LIS`→`MAD`, `MAD`→`CDG`, `CDG`→`LHR`; `estimatedFlightTimeHours = 1.0`, `distanceKm = 1.0`, `routeUsage = 0`.
* 9 named routes with explicit distance and usage:

| Route | Pair | Type | Distance (km) | Usage |
| :--- | :--- | :--- | :--- | :--- |
| `Pati&Patatá` | `OPO`→`LIS` | `SCALED` | 200 | 0 |
| `Iberia Connect` | `OPO`→`MAD` | `DIRECT` | 500 | 2 |
| `TAP Express` | `LIS`→`MAD` | `DIRECT` | 600 | 1 |
| `Air France Iberia Codeshare` | `MAD`→`CDG` | `DIRECT` | 1000 | 5 |
| `Air France - British Airways Alliance` | `CDG`→`LHR` | `DIRECT` | 700 | 8 |
| `British Airways` | `LHR`→`LIS` | `DIRECT` | 900 | 10 |
| `Iberia Regional` | `MAD`→`OPO` | `DIRECT` | 600 | 1 |
| `Air France` | `CDG`→`MAD` | `DIRECT` | 700 | 6 |
| `British Airways` | `LHR`→`CDG` | `DIRECT` | 800 | 7 |

All seeded routes are `ACTIVE`. The name `British Airways` is used twice, since seeding bypasses the uniqueness check.

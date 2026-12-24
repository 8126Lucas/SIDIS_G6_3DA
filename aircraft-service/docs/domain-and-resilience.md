# Aircraft Service — Domain and Resilience (As Implemented)

## 1. Domain Model

The service has two bounded areas: **AircraftCatalog** (models, relational CRUD) and **Aircraft** (hangar instances, Event Sourced).

### 1.1. `AircraftModel` (table `aircraft_models_catalog`)

* `modelName`: assigned identifier (`@Id`).
* `manufacturer`: required.
* `modelImage`: element collection in table `aircraft_images`.
* `aircraftModelSpecs`: embedded `AircraftSpecs` value object:
  * `fuelCapacityLiters` (required), `maximumRangeKm` (required), `cruisingSpeedKph` (required), `standardSeatingCapacity`.
* Annotated with `@JsonCreator` / `@JsonProperty` (alongside `AircraftSpecs`) so model snapshots embedded inside `AircraftRegistered` event payloads can be deserialized cleanly during aggregate rehydration.

### 1.2. `Aircraft` (Event-Sourced Aggregate, persisted in table `aircraft_events`)

`Aircraft` is a pure domain POJO with no JPA entity annotations. Its state is never persisted as a mutable row; instead, it is reconstructed in memory via `Aircraft.rehydrate(List<AircraftEvent>)` by sequentially applying domain events (`apply(AircraftEvent)`):

* `registrationNumber`: aggregate identifier (`aggregate_id` in `aircraft_events`).
* `version`: current stream version derived from the last applied event.
* `model`: `AircraftModel` snapshot restored from `AircraftRegistered`.
* `status`: enum `AircraftAvailability` (`AVAILABLE`, `IN_FLIGHT`, `MAINTENANCE`, `INACTIVE`).
* `manufacturingDate`, `totalOperationalHours`, `totalFlightHours`, `meanRange`.
* `features`: list of string capabilities (`AircraftFeatureAdded`).
* `seatingPack`: `SeatingPack` (`seatingCapacity`, `seatingOrientation`, updated via `AircraftSpecsUpdated`).
* `components`: list of `InstalledComponent` (`serialNumber`, `partNumber`, `status`, updated via `AircraftComponentInstalled` / `AircraftComponentRemoved`).
* `certifications`: list of `AircraftCertification` (`name`, `category`, `startAt`, `expiresAt`, updated via `AircraftCertificationAdded`).

Event Store schema (`aircraft_events`):

* `id` (`UUID` primary key), `aggregate_id` (`VARCHAR`), `version` (`INT`), `schema_version` (`INT`), `event_type` (`VARCHAR`), `payload` (`JSONB`), `user_id` (`VARCHAR`), `created_at` (`TIMESTAMP`).
* Enforces `UNIQUE (aggregate_id, version)` at the database level.

Event Versioning & Upcasting (`AircraftEventUpcaster`):

* Every event carries an explicit `schemaVersion` (currently `1`).
* Before `Aircraft.apply(...)` parses the payload, `AircraftEventUpcaster.upcast(event)` transforms older `JsonNode` structures in memory (e.g., supplying default `meanRange = 0.0` and `status = INACTIVE` when replaying v1 `AircraftRegistered` payloads) without mutating stored historical events.

Aggregate invariants enforced in `Aircraft`:

* A component cannot be `null` or installed twice (same `serialNumber`).
* Certifications, seating configuration, and features cannot be `null`/blank.
* Hour updates must be positive.
* `isReadyForFlight()` is `true` only when status is `AVAILABLE` and all certifications are valid (not expired).

## 2. Lifecycle Rules

New aircraft start as `INACTIVE` with `meanRange = 0.0` upon `AircraftRegistered`.

Transitions applied by `AircraftLifeCycleUpdaterService.changeAvailability(...)`:

| Requested Status | Domain Method | Appended Event Type |
| :--- | :--- | :--- |
| `AVAILABLE` | `activateAircraft()` | `AircraftActivated` |
| `MAINTENANCE` | `sendToMaintenance()` | `AircraftSentToMaintenance` |
| `INACTIVE` | `retireAircraft()` | `AircraftRetired` |
| `IN_FLIGHT` | Rejected with `IllegalArgumentException` (`400`) | — |

`sendAircraftInFlight()` (`AircraftSentInFlight`) exists in the domain and event handler, and is used by `Bootstrap`.

There is no transition guard (for example, any status can move to any other allowed status).

## 3. Use Cases

| Use Case / Service | Responsibility | User Story |
| :--- | :--- | :--- |
| `AddModelUseCase` (`@UseCase`) | Persist a new `AircraftModel` (rejects an existing `modelName` with `409`) | US101, US202 |
| `AircraftModelUpdater` | Patch images, manufacturer, and specs | US201 |
| `AddAircraftUseCase` (`@UseCase`) | Validate model, append `AircraftRegistered` (v1) to Event Store, and publish sync event | US102 |
| `AircraftSearchService` | Lookup, filtered search, counts, features (from Redis) | US103, US104, US205, US206 |
| `AircraftLifeCycleUpdaterService` | Rehydrate `Aircraft` stream, apply availability transition, append event (`v+1`), and publish sync event | US105 |
| `RouteSearchService` | Filter compatible routes | US203 |
| `FlightSearchService` | Count flights per aircraft (from `flight-service`) for model rankings | US204 |
| `AircraftSearchService.findMostUsedModelsByFlyingAircraftHours` | Sum `totalFlightHours` per model for rankings | US204 |
| `FuelEfficiencyService` (`@UseCase`) | Fuel metrics per aircraft and per route | US227 |
| `CalculationsService` | Monthly utilization per aircraft from `flight-service` flights | — |

Classes annotated with `@UseCase` are `@Service`, `@Validated` and `@Transactional`. `UseCaseLoggingAdvice` logs their calls (method, arguments, execution time) through the pointcut `@within(com.sidis.aircraftservice.UseCase)`.

## 4. External Integrations

Synchronous `RestClient` integrations (Eureka load-balanced, shared `RestClient.Builder` from `GlobalRestClientConfig` with `ServiceTokenInterceptor`):

* `route-service`
  * `GET /api/routes` (compatible routes)
  * `GET /api/routes/{routeId}` (fuel efficiency per route)
  * `GET /api/routes/aircraft/{registration}` (declared, not used)
* `flight-service`
  * `GET /api/flights` (fuel efficiency, US204 `assignments` ranking)
  * `GET /api/flights/aircraft/{registration}` (utilization view)

`ServiceTokenInterceptor` adds `Authorization: Bearer <service token>` to every outgoing call; the token comes from `ServiceTokenProvider` (Client Credentials on this service's confidential client, cached until it expires, role `SERVICE`). A request that already has an `Authorization` header (`PeerForwarder`) keeps it. See [`ADR-006`](../../docs/architecture/decisions/ADR-006-user-token-vs-service-token.md).

Contract gaps in the current code:

* `route-service` exposes `GET /api/routes` and `GET /api/routes/{routeId}`, but not `GET /api/routes/aircraft/{registration}`.
* `RouteClientDTO` reads capacity from `routeRequirements.requiredCapacity` (matches `route-service`), but still expects `originAirportIata` and `destinationAirportIata` while `route-service` returns `originIataCode` and `destinationIataCode`; both are deserialized as `null`.
* `FlightClientDTO` maps `flightId`, `aircraftRegistrationNumber`, `scheduledDeparture` and `scheduledArrival` through `@JsonAlias`, but `flight-service` does not return `range` or `flightHours`, so those two fields are always `null` (fuel per route and monthly utilization have no hours to work with).

Inbound consumers of this service (all over `http://aircraft-service` with their own service token, role `SERVICE`):

* `flight-service` → `GET /api/hangar/aircraft/{registrationNumber}` and `GET /api/catalog/{modelName}` when scheduling a flight (its client also declares `GET /api/hangar/aircraft` and `GET /api/hangar/analytics/status-summary`, which no endpoint calls).
* `route-service` has a client for `GET /api/hangar/aircraft` and `GET /api/hangar/aircraft/{registrationNumber}`, but no code calls it.
* `maintenance-service` → `GET /api/hangar/aircraft/{registrationNumber}`, `GET /api/hangar/aircraft?size=1000`.

## 5. Analytics

* **Availability:** registrations grouped per `AircraftAvailability` (`EnumMap`), and counts per status computed in memory from all aircraft in Redis (`AircraftQueryRepository.countByStatus` still exists but is no longer called).
* **Operational hours:** paged query sorted by `totalOperationalHours` descending, returned as an ordered map.
* **Fuel per aircraft:** `fuelCapacityLiters / maximumRangeKm`, rounded to 2 decimals, sorted ascending. In the per-route calculation, an aircraft whose model or specs are missing in Redis counts as `0.0`.
* **Fuel per route:** average L/km of aircraft that flew the route × route `distanceKm`, sorted by `routeId`.
* **Model rankings (US204):** top 5 models by number of flights (`assignments`) or by summed `totalFlightHours` (`flight-hours`).
* **Monthly utilization:** for each aircraft and each of the last 12 months, `sum(flightHours in month) / hours in month × 100`, rounded to 2 decimals.

## 6. Resilience and Concurrency

Optimistic locking:

* For `Aircraft`, optimistic concurrency is enforced by the Event Store (`EventStoreImpl`): appending an event requires the next sequential `version` for `aggregate_id`. If two instances attempt to append the same `(aggregate_id, version)` concurrently, PostgreSQL rejects the insert via `UNIQUE (aggregate_id, version)` and `EventStoreImpl` translates `DataIntegrityViolationException` into `DomainException` (`409 Conflict`).
* `AircraftModel` has no version field; concurrent patches are last-write-wins. Creating a model with an existing `modelName` is rejected (`409`) by a lookup before the save, so two simultaneous `POST`s of the same new name can still both pass the check and the second merges over the first.

Read Model recovery (Replay):

* `AircraftRedisProjector.rebuildFromEventStore()` clears Redis (`deleteAll()`) and replays all event streams from `aircraft_events` ordered by `(aggregate_id, version)`, rehydrating each `Aircraft` and repopulating `AircraftRedis`.

Exception handling:

* Centralized by `GlobalExceptionHandler`.
* `DomainException`, `IllegalStateException` and `ObjectOptimisticLockingFailureException` map to `409 Conflict`.
* Bean validation, malformed JSON, and `IllegalArgumentException` map to `400 Bad Request`.
* `ResourceNotFoundException` maps to `404 Not Found`.
* Unhandled exceptions map to `500 Internal Server Error`.

Outgoing calls:

* [Resilience4j](../../docs/architecture/decisions/ADR-013-circuit-breakers.md) protects `routeRest`, `flightRest`, `routeGrpc`.
* A [semaphore bulkhead](../../docs/architecture/decisions/ADR-016-timeout-bulkhead-fallback.md) limits concurrency per destination and protocol. A full bulkhead rejects the attempt immediately. The circuit ignores this local rejection. Both a full bulkhead and an open circuit return `503` with `ErrorDetails` immediately. The same response applies if a dependency times out or remains unavailable after the allowed attempts.
* `GlobalRestClientConfig` sets 900 ms connect and read timeouts. Each gRPC attempt has a 900 ms deadline.
* [Resilience4j Retry](../../docs/architecture/decisions/ADR-015-retry-backoff-jitter.md) retries REST and gRPC reads once after a transient failure. The default backoff starts at 1 s with ±20% jitter. The circuit records only the final outcome.

Peer forwarding (`PeerForwarder`):

* Used only by `GET /api/hangar/aircraft/{registrationNumber}` when the aircraft is not found locally.
* Asks Eureka for all `aircraft-service` instances, skips the one with the same port as the current instance, and calls `GET /api/hangar/aircraft/{registrationNumber}` on each (relaying the caller's `Authorization` header, so the peer applies the user's own role); any error is ignored. If no peer answers, it throws `ResourceNotFoundException` (`404`, `"Resource not found in any instance"`).
* Peers are told apart only by port, so instances on other hosts that use the same port are skipped.
* The `RestClient` comes from the `@LoadBalanced` builder, which treats the peer's host name or IP as a service id; such names are not registered in Eureka, so the peer call fails and the endpoint returns `404`.

## 7. Security

`AircraftSecurityConfig` makes the service an OAuth2 resource server (WP4, #58; decisions in [`ADR-005`](../../docs/architecture/decisions/ADR-005-keycloak-replaces-auth-service.md) and [`ADR-006`](../../docs/architecture/decisions/ADR-006-user-token-vs-service-token.md)):

* CSRF, form login and HTTP Basic are disabled; sessions are `STATELESS`; `@EnableMethodSecurity` is on.
* Public: `/actuator/health`, `/actuator/info`, `/actuator/prometheus`, the OpenAPI paths (`/api/docs/**`, `/api/swagger-ui/**`, `/swagger-ui/**`, `/v3/api-docs/**`) and `/error`. Every other request needs a valid JWT, also on direct calls to the service port.
* `JwtDecoderConfig` validates the token locally: RS256 signature with the realm JWKS (`aisafe.security.jwk-set-uri`, fetched on first use and cached), `exp`/`nbf`, `iss` = `aisafe.security.issuer-uri` and `aud` containing `aircraft-service`. Any failure → `401` (empty body, `WWW-Authenticate: Bearer`).
* `KeycloakJwtConverter` maps `realm_access.roles` to `ROLE_<role>` and uses `preferred_username` as the principal name.
* The `@PreAuthorize` rules (roles per endpoint: `README.md`, section 2.1) are enforced; a denied rule → `403` (`ErrorDetails`, `Access Denied`, mapped by `GlobalExceptionHandler`).
* Calls to other services use `ServiceTokenInterceptor`: the service token of the confidential client `aircraft-service` (Client Credentials via `ServiceTokenProvider`, cached until it expires, role `SERVICE`). `PeerForwarder` relays the caller's own token to the other instance.
* `PrincipalPropagation` adds the authenticated user to every published RabbitMQ message (header `x-principal`, also on the custom `AmqpTemplate`), so the event store can record the author of each event.

Responsibilities split with the API Gateway:

* The gateway validates signature, issuer and expiry (`401`) and forwards the `Authorization` header unchanged; it adds no headers.
* `aircraft-service` validates the token again, including the audience, and checks the role.

## 8. Bootstrap

`Bootstrap` (`ApplicationRunner`) seeds `aircraft_models_catalog` when empty and appends initial event streams (`AircraftRegistered`, status transitions, `AircraftSpecsUpdated`, `AircraftFeatureAdded`, `AircraftCertificationAdded`, `AircraftComponentInstalled`) to `aircraft_events` via `EventStoreImpl` when no events exist. On every start, it reads all models from PostgreSQL and rehydrates every `Aircraft` stream from `aircraft_events` (`Aircraft.rehydrate(...)`), publishing sync events to RabbitMQ (`republishModels`, `republishAircrafts`) so Redis is rebuilt from the event store. Seed data:

* 13 aircraft models (Boeing, Airbus, Embraer, Bombardier, ATR).
* 9 aircraft: `CS-TUA` (`INACTIVE`), `D-ABXA` (`AVAILABLE`), `F-HXKA` (`MAINTENANCE`), `G-X321`, `N789DL` (`INACTIVE`), `PR-EMJ` (`IN_FLIGHT`), and `TEST-001`, `TEST-002`, `TEST-003` (`INACTIVE`), with seating packs, features, certifications, and installed components.
# Access Matrix — Role × Endpoint

**Source of truth:** the `@PreAuthorize` annotations in each controller (this table was generated from them for issue #58). Decisions: [ADR-005](architecture/decisions/ADR-005-keycloak-replaces-auth-service.md) and [ADR-006](architecture/decisions/ADR-006-user-token-vs-service-token.md).

## 1. Roles (Keycloak realm `aisafe`)

| Role | Seed user | Replaces | Can do |
| :--- | :--- | :--- | :--- |
| `ADMIN` | `admin` | `BACKOFFICE` | Every endpoint. |
| `FLIGHT_PLANNER` | `planner` | `ATCC` | Aircraft, airports, routes and flights: planning operations and their reads. |
| `MAINTENANCE_ENGINEER` | `engineer` | `MAINTENANCE_TECHNICIAN`, `MAINTENANCE_SUPERVISOR` | Maintenance templates, records, reports and parts; reading an aircraft. |
| `AUDITOR` | `auditor` | — (new) | Read-only: every `GET`, including the event history. No `POST`/`PATCH`. |
| `SERVICE` | `service-account-<client>` | `X-Gateway-Secret` | Only the endpoints that another service calls (Client Credentials token). |

Seed user passwords come from `AISAFE_<USER>_PASSWORD` (see `.env.example`); they are not in the repository.

## 2. Rules

* No token, an expired token, a token from another issuer, a token whose `aud` does not contain the service's client id, or a bad signature → **`401`** (from the gateway or the service).
* A valid token without one of the roles listed for the endpoint → **`403`**.
* `ADMIN` is on every endpoint; `AUDITOR` is on every `GET` that has a role rule.
* ¹ No `@PreAuthorize`: any valid token from the realm is enough (any role, including `SERVICE`).
* ² The annotation also lists `ATCC`, `BACKOFFICE`, `MAINTENANCE_SUPERVISOR` and `MAINTENANCE_TECHNICIAN`, old role names that do not exist in the realm. They have no effect; the table shows the roles that work.
* `/api/v3/**`: reached through the gateway (`/api/v3/aircraft/**` → aircraft-service, `/api/v3/flights/**` → flight-service). Same JWT validation as the other endpoints. The saga started by `POST /api/v3/flights` carries the user (`principal`) in every SFO command and reply (body and header `x-principal`), and `SfoSagaInstance.principal` records who started it.
* Public without a token: `/actuator/health`, `/actuator/info`, `/actuator/prometheus` and the OpenAPI pages.

## 3. Matrix

### aircraft-service

| Method | Path | `ADMIN` | `FLIGHT_PLANNER` | `MAINTENANCE_ENGINEER` | `AUDITOR` | `SERVICE` |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: |
| `GET` | `/api/catalog/{modelName}` ¹ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `POST` | `/api/catalog/model` | ✓ |  |  |  |  |
| `PATCH` | `/api/catalog/model/{modelName}` | ✓ |  |  |  |  |
| `GET` | `/api/catalog/rankings` ¹ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `POST` | `/api/hangar/aircraft` | ✓ | ✓ |  |  |  |
| `GET` | `/api/hangar/aircraft/{registrationNumber}` | ✓ | ✓ | ✓ | ✓ | ✓ |
| `GET` | `/api/hangar/aircraft/{registrationNumber}/status` ¹ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `PATCH` | `/api/hangar/aircraft/{registrationNumber}` | ✓ |  |  |  |  |
| `GET` | `/api/hangar/aircraft` | ✓ | ✓ |  | ✓ | ✓ |
| `GET` | `/api/hangar/aircraft/{registrationNumber}/compatible-routes` | ✓ | ✓ |  | ✓ |  |
| `GET` | `/api/hangar/analytics/aircraft-availability` | ✓ | ✓ |  | ✓ |  |
| `GET` | `/api/hangar/analytics/status-summary` | ✓ | ✓ |  | ✓ | ✓ |
| `GET` | `/api/hangar/analytics/fuel-efficiency` | ✓ |  |  | ✓ |  |
| `GET` | `/api/hangar/analytics/operational-hours` | ✓ |  |  | ✓ |  |
| `GET` | `/api/hangar/analytics/fuel-efficiency/aircraft` | ✓ |  |  | ✓ |  |
| `GET` | `/api/hangar/analytics/fuel-efficiency/routes` | ✓ |  |  | ✓ |  |
| `GET` | `/api/hangar/aircraft-features` | ✓ |  |  | ✓ |  |
| `GET` | `/api/hangar/view/utilization` | ✓ |  |  | ✓ |  |
| `GET` | `/api/welcome` ¹ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `GET` | `/api/v3/aircraft/{id}/state` ² | ✓ | ✓ | ✓ | ✓ |  |

### airport-service

| Method | Path | `ADMIN` | `FLIGHT_PLANNER` | `MAINTENANCE_ENGINEER` | `AUDITOR` | `SERVICE` |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: |
| `POST` | `/api/airports` | ✓ |  |  |  |  |
| `POST` | `/api/airports/{iataCode}/certifications` | ✓ | ✓ |  |  |  |
| `GET` | `/api/airports/{iataCode}` | ✓ | ✓ |  | ✓ | ✓ |
| `GET` | `/api/airports` | ✓ | ✓ |  | ✓ |  |
| `PATCH` | `/api/airports/{iataCode}/status` | ✓ |  |  |  |  |
| `PATCH` | `/api/airports/{iataCode}/details` | ✓ | ✓ |  |  |  |
| `GET` | `/api/airports/{iataCode}/routes` | ✓ | ✓ |  | ✓ |  |
| `GET` | `/api/airports/busiest` | ✓ |  |  | ✓ |  |
| `GET` | `/api/airports/grouped` | ✓ | ✓ |  | ✓ |  |
| `POST` | `/api/airports/import` | ✓ |  |  |  |  |

### flight-service

| Method | Path | `ADMIN` | `FLIGHT_PLANNER` | `MAINTENANCE_ENGINEER` | `AUDITOR` | `SERVICE` |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: |
| `GET` | `/api/flights` ¹ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `POST` | `/api/flights/scheduled` | ✓ | ✓ |  |  |  |
| `GET` | `/api/flights/aircraft/{registrationNumber}` | ✓ | ✓ |  | ✓ | ✓ |
| `GET` | `/api/flights/reports/route-utilization` | ✓ |  |  | ✓ |  |
| `POST` | `/api/v3/flights` (starts the SFO saga) | ✓ | ✓ |  |  |  |
| `GET` | `/api/v3/flights/sagas/{sagaId}` | ✓ | ✓ |  | ✓ |  |

### maintenance-service

| Method | Path | `ADMIN` | `FLIGHT_PLANNER` | `MAINTENANCE_ENGINEER` | `AUDITOR` | `SERVICE` |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: |
| `GET` | `/api/welcome` ¹ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `POST` | `/api/maintenance/templates` | ✓ |  | ✓ |  |  |
| `GET` | `/api/maintenance/templates/{id}` | ✓ |  | ✓ | ✓ |  |
| `GET` | `/api/maintenance/templates` ¹ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `POST` | `/api/maintenance/record` | ✓ |  | ✓ |  |  |
| `GET` | `/api/maintenance/records/{id}` | ✓ |  | ✓ | ✓ |  |
| `PATCH` | `/api/maintenance/records/{id}/status` | ✓ |  | ✓ |  |  |
| `GET` | `/api/maintenance/turnaround-average` | ✓ |  | ✓ | ✓ |  |
| `GET` | `/api/maintenance/ongoing` | ✓ |  | ✓ | ✓ |  |
| `GET` | `/api/maintenance/reports/costs` | ✓ | ✓ |  | ✓ |  |
| `GET` | `/api/maintenance/alerts` | ✓ | ✓ | ✓ | ✓ |  |
| `PATCH` | `/api/maintenance/records/{id}` | ✓ |  | ✓ |  |  |
| `PATCH` | `/api/maintenance/records/{id}/complete` | ✓ |  | ✓ |  |  |
| `GET` | `/api/maintenance/reports/hours` | ✓ | ✓ |  | ✓ |  |
| `GET` | `/api/maintenance/records` ¹ | ✓ | ✓ | ✓ | ✓ | ✓ |
| `GET` | `/api/maintenance/parts/inventory` | ✓ |  | ✓ | ✓ |  |
| `GET` | `/api/maintenance/parts/low-stock` | ✓ |  | ✓ | ✓ |  |

### route-service

| Method | Path | `ADMIN` | `FLIGHT_PLANNER` | `MAINTENANCE_ENGINEER` | `AUDITOR` | `SERVICE` |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: |
| `POST` | `/api/routes` | ✓ | ✓ |  |  |  |
| `PATCH` | `/api/routes/{routeId}` | ✓ | ✓ |  |  | ✓ |
| `GET` | `/api/routes/{routeId}/history` | ✓ | ✓ |  | ✓ |  |
| `GET` | `/api/routes/from/{airportIataCode}` | ✓ | ✓ |  | ✓ | ✓ |
| `GET` | `/api/routes/{routeId}` | ✓ | ✓ |  | ✓ | ✓ |
| `GET` | `/api/routes` | ✓ | ✓ |  | ✓ | ✓ |
| `GET` | `/api/routes/active` | ✓ | ✓ |  | ✓ |  |
| `GET` | `/api/routes/total-distance` | ✓ | ✓ |  | ✓ |  |
| `GET` | `/api/routes/export/geojson` | ✓ |  |  | ✓ |  |
| `GET` | `/api/routes/export/kml` | ✓ |  |  | ✓ |  |
| `GET` | `/api/routes/alternatives` | ✓ | ✓ |  | ✓ |  |

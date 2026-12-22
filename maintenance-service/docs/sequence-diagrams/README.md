# Maintenance Service — Sequence Diagrams and Dynamic Views (As Implemented)

This document describes runtime behavior aligned with the current code implementation.

---

## 1. Scenario 1: Template and Record Queries

### Description

Scenario 1 contains local read operations exposed by `MaintenanceRecordController`:

* **Flow A:** `GET /api/maintenance/templates/{id}` (US117)
* **Flow B:** `GET /api/maintenance/records/{id}` (US119)
* **Flow C:** `GET /api/maintenance/records?aircraft=&attribute=&initialDate=&finalDate=` (US218)
* **Flow D:** rejected requests (`401` without a valid token, `403` for a denied role)

In every flow the API Gateway first validates the JWT and forwards it unchanged; the service validates it again (signature, issuer, audience) and checks the role before the controller runs.

### Sequence Diagram Source

* `scenario-1-query-maintenance.puml`

### Key Steps

#### Flow A — Template by Id

1. Client requests one template.
2. Controller delegates to `MaintenanceTemplateSearchService.findByTemplateId(...)` on Redis, which finds the template (`200`).
3. A missing template is passed to `PeerForwarder` (with service id `aircraft-service`); the forwarded call fails and the result is `404`.
4. Otherwise the controller maps to `MaintenanceTemplateResponse` and returns `200 OK`.

#### Flow B — Record by Id

1. Client requests one record.
2. Controller delegates to `MaintenanceRecordProgressService.findById(...)`, which calls `findByRecordId(...)` on the command repository (PostgreSQL), so this endpoint still sees seeded and newly created records.
3. Missing record throws `DomainException` → `404`.
4. Controller maps to `MaintenanceRecordResponse` and returns `200 OK`.

#### Flow C — Search Records

1. When `aircraft` is set, the controller checks it in `aircraft-service` (`404` if missing). The call forwards the caller's token; `aircraft-service` accepts the maintenance roles for this lookup.
2. `MaintenanceRecordSearchService` loads every record from Redis and filters in memory by registration, attribute (through the template read model) and start date range; every filter is optional.
3. The result is sorted by record id (newest first), the requested page is cut from it, and the controller returns `200 OK`.

#### Flow D — Rejected Requests

1. A request without a valid `Authorization: Bearer` header is stopped by the gateway with `401` (empty body).
2. A direct call to the service port without a valid Bearer token is stopped by the resource server filter with `401` (empty body).
3. Paths containing `/actuator`, `/h2-console`, `/swagger-ui` or `/api-docs` are not checked.

---

## 2. Scenario 2: Register Template, Register Record and Advance Status

### Description

Scenario 2 describes the write flows in `POST /api/maintenance/templates` (US115), `POST /api/maintenance/record` (US116), `PATCH /api/maintenance/records/{id}/status` and `PATCH /api/maintenance/records/{id}/complete` (US119).

### Sequence Diagram Source

* `scenario-2-register-maintenance.puml`

### Key Steps

#### Register Template

1. Client sends name, expected duration, checklist, operation and attribute.
2. Bean validation or an unknown enum value → `400`.
3. `AddMaintenanceTemplateUseCase` saves the template in PostgreSQL and publishes `maintenancetemplate.event.created`; the controller returns `201 Created` with the created template (including `templateId`).
4. `MaintenanceTemplateRedisProjector` writes `MaintenanceTemplate:<templateId>` to Redis.

#### Register Record

1. Controller calls `aircraft-service` `GET /api/hangar/aircraft/{registrationNumber}` (`404` if missing).
2. Controller calls `AddMaintenanceRecordUseCase.executeShort(...)` with the registration returned by `aircraft-service` and the `templateId`.
3. The use case loads the template from PostgreSQL (`404` if missing), saves the record as `INLINE` and publishes `maintenance.event.created`.
4. Controller returns `201 Created` with the created record; `MaintenanceRecordRedisProjector` writes `MaintenanceRecord:<recordId>` to Redis.

#### Advance Status

1. Controller parses `status` (`400` if unknown) and calls `advanceStatus(...)`.
2. Missing record → `404`.
3. `ONGOING` → `markAsOngoing()`, saved in PostgreSQL, `maintenance.event.updated` published, `200 OK` with the record.
4. `COMPLETED` or `INLINE` → `DomainException` → `404`.

#### Complete Record

1. Controller calls `completeRecord(id, notes, tasksDone, endDate)`.
2. Missing record → `404`.
3. `markAsCompleted(...)` rejects an already completed record (`409`) and a missing or earlier-than-start `endDate` (`400`).
4. The record is saved as `COMPLETED` with the done list and end date, `maintenance.event.updated` is published, and `200 OK` returns the record.

---

## 3. Scenario 3: Maintenance Reports and Alerts

### Description

Scenario 3 describes flows that depend on `aircraft-service`:

* **Flow A:** `GET /api/maintenance/reports/costs?groupBy=model` (US220)
* **Flow B:** `GET /api/maintenance/alerts` (US222)

### Sequence Diagram Source

* `scenario-3-maintenance-reports.puml`

### Key Steps

#### Flow A — Costs by Model

1. `MaintenanceReportService` loads all records.
2. For each record, `AircraftRestClientService` calls `GET /api/hangar/aircraft/{registration}` with the service token (`ServiceTokenInterceptor`) and reads `modelName` (`""` on `404`).
3. Costs (`quantity × price` of used parts) are summed per model and sorted.
4. Controller returns `200 OK`.

#### Flow B — Maintenance Alerts

1. `MaintenanceAlertService` loads `COMPLETED` records.
2. `AircraftRestClientService.findAll()` calls `GET /api/hangar/aircraft?size=1000` and reads the JSON array.
3. For each aircraft, the last completed record (by `endDate`) is found; an alert is raised when there is none, when it is at least `calendarDaysThreshold` days old, or when `totalFlightHours >= flightHoursThreshold`.
4. Controller returns `200 OK` with the alerts.

Notes:

* REST calls have 2-second timeouts and gRPC calls have a 3-second deadline. Transient failures get one retry. A persistent failure returns `500` and an open circuit returns `503`.
* `GET /api/maintenance/turnaround-average` (US221) follows the same per-record model lookup as Flow A.

---

## 4. Exception and Resilience Summary

| Exception Type | Current Mapping |
| :--- | :--- |
| `ResourceNotFoundException` | `404 Not Found` |
| `MethodArgumentNotValidException` | `400 Bad Request` |
| `HttpMessageNotReadableException` | `400 Bad Request` |
| `IllegalArgumentException` | `400 Bad Request` |
| `DomainException` | `404 Not Found` |
| `ObjectOptimisticLockingFailureException` | `409 Conflict` |
| `IllegalStateException` | `409 Conflict` |
| `Exception` | `500 Internal Server Error` |

Optimistic locking exists (`@Version` on `MaintenanceRecord`) and conflicts map to `409`. Downstream `RestClient` reads have 2-second timeouts and one retry on transient failures. Unhandled failures map to `500`. The `401` from the gateway or from the service (missing or invalid token) is not an `ErrorDetails` payload; a denied role answers `403` as `ErrorDetails` (`Access Denied`).

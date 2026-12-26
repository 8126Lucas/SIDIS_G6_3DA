# Maintenance Service (`maintenance-service`) — C4 Level 3 Component View (As Implemented)

This document describes the current internal component architecture at C4 Level 3 based on implemented classes.

---

## 1. Current Component Responsibilities

The `maintenance-service` currently exposes two controllers and the following main application services:

* **`MaintenanceSecurityConfig`**
   * Stateless `SecurityFilterChain` as an OAuth2 resource server (`JwtDecoderConfig`, `KeycloakJwtConverter`, `@EnableMethodSecurity`): `401` without a valid token, `403` for a denied role.
* **`MaintenanceRecordController`** (`/api/maintenance`)
   * Templates under `/templates/**`.
   * Record creation under `/record` and record operations under `/records/**`.
   * Reports under `/ongoing`, `/reports/costs`, `/turnaround-average`, `/alerts`.
   * Parts under `/parts/**`.
* **`LandingController`** (`/api`)
   * `GET /welcome`.
* **Command side** (writes to PostgreSQL, then publishes an event):
   * **`AddMaintenanceTemplateUseCase`**: saves a template (`maintenancetemplate.event.created`).
   * **`AddMaintenanceRecordUseCase`**: loads the template from PostgreSQL and saves a record (`maintenance.event.created`).
   * **`MaintenanceRecordProgressService`**: `ONGOING` and `COMPLETED` transitions, template attribute change (saves the template and publishes `maintenancetemplate.event.updated` and `maintenance.event.updated`); also contains the unexposed `updateProgress`.
* **Query side** (reads only from Redis):
   * **`MaintenanceTemplateSearchService`**: template lookup by id and listing; also used to embed the template in every record response.
   * **`MaintenanceRecordSearchService`**: record search (loads every record from Redis, filters and pages in memory; uses `MaintenanceTemplateSearchService` for the attribute filter).
* **`MaintenanceReportService`**
   * Ongoing records, costs per aircraft/model, turnaround average per model.
* **`MaintenanceAlertService`**
   * Alerts by days since last completed maintenance and by flight hours.
* **`PartsInventoryService`**
   * Used parts summary and low-stock alerts.
* **`MaintenanceTemplateCommandRepository`** / **`MaintenanceRecordCommandRepository`**
   * Spring Data JPA over PostgreSQL (`maintenance_db`): the write model.
* **`MaintenanceTemplateQueryRepository`** / **`MaintenanceRecordQueryRepository`**
   * Spring Data Redis over the Redis cluster: hashes `MaintenanceTemplate:<id>` and `MaintenanceRecord:<id>`.
* **`RabbitMQConfig`**
   * Topic exchanges `maintenance.exchange` and `maintenancetemplate.exchange`, durable queues `maintenance.sync.queue` and `maintenancetemplate.sync.queue`, JSON converter.
* **`MaintenanceRecordRedisProjector`** / **`MaintenanceTemplateRedisProjector`**
   * `@RabbitListener`s that write each sync event into Redis; both instances share the queues, so each event is projected once.
* **`GlobalExceptionHandler`**
   * Cross-cutting HTTP error normalization (`ErrorDetails`).
* **`UseCaseLoggingAdvice`**
   * AOP logging of `@UseCase` classes (`@within` pointcut).
* **`Bootstrap`**
   * Seeds 4 templates and 4 records in PostgreSQL when it is empty, then republishes every template and record on every start, so Redis is rebuilt from PostgreSQL.

External integration clients:

* `AircraftRestClientService` -> `aircraft-service` (one Resilience4j retry on transient read failures)
* `PeerForwarder` -> other instances of the given service id (template lookup on a local miss; called with `aircraft-service`)
* Both are built from the shared `GlobalRestClientConfig` builder (900 ms connect and read timeouts, `ServiceTokenInterceptor` adding the Keycloak service token from `ServiceTokenProvider`).

---

## 2. Architecture Diagram Source

PlantUML source file:

* `architecture-c4-level3.puml`

---

## 3. Data Flow and Dependencies

1. Inbound requests arrive through the API Gateway for `/api/maintenance/**`; the gateway validates the JWT and forwards it, and the service validates it again (`401`) and checks the role (`403`).
2. The resource server filter validates the Bearer token before any controller runs (`401` when missing or invalid).
3. Template creation goes to `AddMaintenanceTemplateUseCase`, which saves in PostgreSQL and publishes to `maintenancetemplate.exchange`.
4. Record creation checks the aircraft through `AircraftRestClientService`, then `AddMaintenanceRecordUseCase` loads the template from PostgreSQL, saves the record and publishes to `maintenance.exchange`.
5. Status changes, completion and attribute changes use `MaintenanceRecordProgressService` over PostgreSQL and publish `maintenance.event.updated`.
6. The projectors write the events into the Redis cluster.
7. Template and record reads, searches, reports, alerts and parts summaries read Redis; reports and alerts also call `aircraft-service` for model names and flight hours. A template lookup that misses in Redis is passed to `PeerForwarder`.
8. Exceptions are transformed by `GlobalExceptionHandler` into `ErrorDetails` payloads.

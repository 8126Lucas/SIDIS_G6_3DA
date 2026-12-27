# AISafe Flight Management System — Global Architecture & System Documentation

Welcome to the central system architecture repository for the **AISafe Flight Management System**. 

This `docs/` folder contains the high-level system architectural blueprints, C4 level models, inter-service communications, security topologies, and links to individual microservice documentations.

---

## 1. System Overview & Bounded Contexts

The **AISafe Flight Management System** is a distributed, microservice-based platform built on **Java 21** and **Spring Boot 3.x**. It provides full-lifecycle support for airline operations, including fleet management, airport infrastructure, maintenance records, route definitions and flight scheduling, with authentication and authorisation delegated to Keycloak.

In iteration 2 the system runs on **five PCs**, with **two instances of every component** spread over them, a load balancer in front of the gateways, and a shared data layer (PostgreSQL, Redis, RabbitMQ) used by every business service with data, all following CQRS.

### Core Ecosystem Components

* **HAProxy (`443`, PC1):** Single entry point (`https://192.168.137.1`). Balances connections between the two gateways (round robin) and stops using a gateway that does not answer.
* **API Gateway (`7979` PC1, `7980` PC4, HTTPS):** Spring Cloud Gateway (WebFlux), OAuth2 resource server. Validates the Keycloak JWT and routes requests to the services through Eureka, forwarding the token.
* **Discovery Service (`8761` PC1, `8762` PC3):** Two peer Spring Cloud Netflix Eureka Server nodes for the service registry and client-side load balancing.
* **Keycloak (`8180`, PC1):** OAuth2 / OIDC authorization server (realm `aisafe`, `keycloak/realm-aisafe.json`): users and roles, user tokens (client `aisafe-web`) and service tokens (one confidential client per service, Client Credentials). Replaced `auth-service` in iteration 3 ([ADR-005](architecture/decisions/ADR-005-keycloak-replaces-auth-service.md)). Every business service validates the JWT itself and checks the role of each endpoint ([access matrix](security-access-matrix.md)).
* **Aircraft Service (`8081 - 8090`):** Manages aircraft models, operational specifications, and fleet hangar instances. CQRS: PostgreSQL + Redis + RabbitMQ.
* **Airport Service (`8091 - 8100`):** Manages airport infrastructure, runway specs, and OpenCSV data imports. CQRS: PostgreSQL + Redis + RabbitMQ.
* **Maintenance Service (`8121 - 8130`):** Manages checklists, maintenance logs, and scheduled aircraft overhauls. CQRS: PostgreSQL + Redis + RabbitMQ.
* **Route Service (`8131 - 8140`):** Manages flight routes, network distances, and waypoint histories. CQRS: PostgreSQL + Redis + RabbitMQ.
* **Flight Operations Service (`8111 - 8120`):** Handles flight schedules, route assignments, real-time status transitions, and utilization metrics. CQRS: PostgreSQL + Redis + RabbitMQ.
* **Data and messaging:** PostgreSQL 15 (PC5) as write store, one Redis cluster per business service as read store, RabbitMQ 3.12 for the synchronisation events (AMQPS only, port `5671` in the containers).
* **Transport security (WP4 #59):** REST and gRPC between the gateway and the services and between services, the RabbitMQ connections and the Prometheus scrape use **mutual TLS** with certificates of the group's private CA (`pki/generate-certs.sh`, Spring profile `mtls`). Passwords and keys come from `.env`, never from Git, and CI scans every commit with gitleaks ([security-mtls-and-secrets.md](security-mtls-and-secrets.md)).
* **Metrics, health checks and alerts (WP2 #61):** Prometheus (`9090`, PC1) scrapes the Actuator metrics of the instances registered in Eureka and the RabbitMQ queues (over mTLS).
  * Every service has liveness and readiness groups; readiness of the business services depends on PostgreSQL and RabbitMQ.
  * Grafana has three dashboards as code: HTTP per service (request rate, errors, p50/p95/p99), RabbitMQ queues (depth, DLQs) and SFO Sagas (started, completed, compensated by reason, duration).
  * Versioned alert rules with `promtool` tests: p95 above 500 ms, a circuit breaker open for more than 1 minute and more than 5 % of the Sagas compensated in 5 minutes, with a runbook ([observability-metrics-and-alerts.md](observability-metrics-and-alerts.md), [ADR-018](architecture/decisions/ADR-018-metrics-dashboards-and-alerts-as-code.md)).
* **Tracing and centralized logs (WP2 #60):** with OpenTelemetry, every request gets one trace across HTTP, gRPC and RabbitMQ.
  * **Jaeger** (`16686`, PC1) stores the traces.
  * **Loki** (`3100`, PC1) stores the logs, searchable by `trace_id` and `sagaId` and kept for 7 days.
  * **Grafana** (`3000`, PC1) links a log line to its trace.
  * Credentials are masked before export ([observability-tracing-and-logs.md](observability-tracing-and-logs.md), [ADR-011](architecture/decisions/ADR-011-loki-jaeger-vs-elk-zipkin.md)).

---

## 2. Global Architecture Diagrams Directory

This root `docs/` directory is structured to host the global system views and cross-cutting specifications:

``
docs/
├── README.md                              # This global index and system blueprint
├── system-context-c4-level1.puml          # C4 Level 1: System Context Diagram (PlantUML)
├── container-diagram-c4-level2.puml       # C4 Level 2: Container Architecture Diagram (PlantUML)
├── global-logical-view-level1.puml        # UML Logical View Level 1 (Socket/Lollipop P2P Forwarding)
├── physical-view-deployment.puml          # Physical View: containers per PC, ports, entry point, data stores
├── domain-model-ddd.puml                  # UML class diagram of the domain model per bounded context (DDD)
├── global-network-and-ports.md            # HAProxy, PC distribution, ports, routing, security, inter-service calls
├── security-access-matrix.md              # Keycloak roles and the role x endpoint matrix (generated from @PreAuthorize)
├── data-architecture-cqrs.md              # PostgreSQL, CQRS with Redis, RabbitMQ synchronisation, known gaps
├── cqrs-data-flow.puml                    # Sequence: command -> PostgreSQL -> RabbitMQ -> Redis -> query
├── security-mtls-and-secrets.md           # Private CA, certificate management, mTLS, RabbitMQ TLS, secrets, gitleaks, tests
├── ci-cd-pipelines.md                     # GitHub Actions CI (secret scan, E2E and mTLS tests) and CD (Docker images)
├── observability-tracing-and-logs.md      # OpenTelemetry tracing (Jaeger), centralized logs (Loki), Grafana, RGPD, diagnosis guide
├── observability-metrics-and-alerts.md    # Health groups, latency histogram, Grafana dashboards, alert rules, runbook, evidence
├── observability/                         # Saved Jaeger traces (traces/), dashboard/alert screenshots (metrics/), failure experiment logs and captures (failures/) and quality evaluation evidence (quality/)
├── sfo-resilience-validation.md           # Integration tests of the SFO Saga and WP3, group 6 parameters
├── failure-experiments.md                 # Failure experiments on Kubernetes: participant down, RabbitMQ restart (F1), results
├── quality-evaluation-iso25010.md         # ISO/IEC 25010: reliability, compatibility, security, performance (13 scenarios with evidence)
├── wp1-sagas.md                           # SFO and GAUM workflows, diagrams and comparison
├── adr/                                   # ADR index (decision, author, status) and template
├── architecture/decisions/                # ADRs (003-004 event store, 005-006 Keycloak/tokens, 007 SFO, 008 gRPC, 009 mTLS, 010 secrets, 011 traces/logs, 012 GAUM, 013 circuit breakers, 014 DLQs, 015 retries, 016 timeouts, 017 RGPD, 018 metrics/alerts)
└── postman/
    ├── README.md                                     # How to run the collection and how it is organised
    ├── AISafe-Global-System.postman_collection.json  # Global Postman integration collection
    ├── AISafe-Local.postman_environment.json         # Postman environment for the local system
    ├── AISafe-Lab.postman_environment.json           # Postman environment for the lab (HAProxy)
    └── SIDIS HTTP Tests.postman_collection.json      # HTTP test collection run by CI
``

---

## 3. High-Level Architectural Blueprints

### 3.1. C4 Level 1 — System Context Diagram
* **File:** `system-context-c4-level1.puml`
* **Scope:** Defines the system boundary of the AISafe platform and its interactions with external actors (*Admin*, *Flight Planner*, *Maintenance Engineer*, *Auditor*) and Keycloak via REST/HTTPS clients (Postman).

### 3.2. C4 Level 2 — Container Diagram
* **File:** `container-diagram-c4-level2.puml`
* **Scope:** Illustrates the internal container structure: **HAProxy** in front of the two **API Gateway** instances, the routing to the microservices, the two **Eureka** nodes, the write store (**PostgreSQL**), read store (**Redis cluster**) and message broker (**RabbitMQ**) of the business services, **Keycloak** (tokens, JWKS, Client Credentials), **Prometheus** and the observability stack (**Jaeger**, **Loki**, **Grafana**). Inter-service REST calls are listed in `global-network-and-ports.md`, section 8.

### 3.3. UML Logical View — Level 1
* **File:** `global-logical-view-level1.puml`
* **Scope:** Each component with two `<<instance>>` clones, its provided REST interface (lollipop) and the interfaces it requires from other components (socket). Shows the peer forwarding between clones as implemented: it works in Aircraft Service; Maintenance Service forwards to the wrong service id (`aircraft-service`); Airport, Flight and Route have a `PeerForwarder` class that no controller calls.

### 3.4. Physical View — Deployment
* **File:** `physical-view-deployment.puml`
* **Scope:** The five PCs and the containers each one starts (`docker compose --profile pc<n>`): two instances of every component, HAProxy, Prometheus, Grafana, Jaeger and Loki on PC1, PostgreSQL and two RabbitMQ nodes on PC5, and the Redis nodes spread over the PCs, with their host ports.

### 3.5. Data Architecture — CQRS and Synchronisation
* **Files:** `data-architecture-cqrs.md`, `cqrs-data-flow.puml`
* **Scope:** Why SQLite was replaced by a central PostgreSQL, how the five business services split commands (PostgreSQL) from queries (Redis cluster), the two implementations of that pattern in the team, the RabbitMQ exchanges and queues that project each write into Redis, and the gaps found when running the current code.

### 3.6. Domain Model (DDD) — UML Class Diagram
* **File:** `domain-model-ddd.puml`
* **Scope:** One package per bounded context (Flight Operations, Maintenance, Route, Aircraft, Airport; identity and access now live in Keycloak) with its aggregate roots, entities and value objects as mapped in JPA. Contexts reference each other only by identifier (registration number, IATA code, route id, usernames), resolved over HTTP/REST.

### 3.7. CI/CD
* **File:** `ci-cd-pipelines.md`
* **Scope:** The CI workflow scans the whole history for secrets (gitleaks), compiles (fail-fast), then starts the system on the runner for the Java end-to-end tests and the Postman tests, and runs the mTLS tests against a TLS-only RabbitMQ; the CD workflow publishes Docker images to the GitHub Container Registry after a successful CI run.

### 3.8. mTLS, Certificates and Secrets
* **File:** `security-mtls-and-secrets.md` (decisions in ADR-009 and ADR-010)
* **Scope:** Which connections use mTLS, the private CA and the certificates (validity, SANs, roles), how to generate them and share them between the five PCs, renewal and rotation, the RabbitMQ TLS configuration, the rule that secrets only come from `.env`, the gitleaks scan and the `Mtls*Test` tests.

### 3.9. Observability — Tracing, Logs and RGPD
* **File:** `observability-tracing-and-logs.md` (decision in ADR-011)
* **Scope:**
  * How the trace context crosses HTTP, gRPC and RabbitMQ, and the noise that is filtered.
  * How logs reach Loki with `trace_id`/`sagaId`, with useful LogQL queries.
  * RGPD: credential masking in spans and logs, pseudonymization (`preferred_username` only), retention (Loki 7 days, Jaeger in memory) and the tests that check it.
  * A step-by-step guide to diagnose a request.

### 3.9.1. Observability — Metrics, Health Checks, Dashboards and Alerts
* **File:** `observability-metrics-and-alerts.md` (decision in ADR-018)
* **Scope:**
  * Liveness and readiness groups, and why Kubernetes does not use the business services' readiness yet (TCP probes because of mTLS).
  * The HTTP latency histogram with a bound at 500 ms, the Resilience4j, RabbitMQ and Saga metrics, and where Prometheus finds its targets (Eureka in Compose, Kubernetes pod discovery in Helm).
  * The three Grafana dashboards, the alert rules and their runbook.
  * How each alert was fired on purpose (`promtool` tests and live experiments), with screenshots.

### 3.10. WP1 — Sagas
* [SFO and GAUM](wp1-sagas.md) compares the workflows and their failure handling.
* [ADR-007](architecture/decisions/ADR-007-sfo-orchestrated-saga.md) describes flight scheduling with orchestration.
* [ADR-012](architecture/decisions/ADR-012-gaum-choreographed-saga.md) proposes choreography for unscheduled maintenance.

### 3.11. WP3 — Resilience and Quality
* [ADR-013](architecture/decisions/ADR-013-circuit-breakers.md) describes the REST and gRPC circuit breakers, the group 6 threshold and the recovery tests.
* [ADR-014](architecture/decisions/ADR-014-rabbitmq-dead-letters.md) covers RabbitMQ listener retries, queue migration, dead-letter inspection and integration tests.
* [ADR-015](architecture/decisions/ADR-015-retry-backoff-jitter.md) defines which reads can be retried and how backoff and jitter limit retries.
* [ADR-016](architecture/decisions/ADR-016-timeout-bulkhead-fallback.md) covers the 900 ms timeout, concurrency limits and HTTP 503 fallback.
* [SFO and resilience validation](sfo-resilience-validation.md) lists the scenarios, group 6 checks and commands to reproduce the integration tests.
* [Failure experiments](failure-experiments.md) stops a participant and RabbitMQ with Sagas in progress on the Kubernetes deployment: hypothesis, fault, results of the 15 runs, evidence and the problems found (#62).
* [Quality evaluation (ISO/IEC 25010)](quality-evaluation-iso25010.md) rates reliability, compatibility, security and performance with quality attribute scenarios linked to measurements, and lists what to improve first (#62).

### 3.12. Architecture Decision Records and RGPD
* [ADR index](adr/README.md): every decision with its author and status, and the [template](adr/template.md) for new ones.
* [ADR-017](architecture/decisions/ADR-017-rgpd-erasure-and-immutable-events.md): which personal data the system stores, how to erase it without breaking the event store, retention and protection.

---

## 4. Master Network Topology & Allocated Service Ports

All microservices run within designated port ranges to facilitate cloning and scaling. Clients only use HAProxy (`443`); the other ports are used between PCs.

| Service / Infrastructure Component | Ports (instance 1 / instance 2) | Protocol / Technology |
| :--- | :--- | :--- |
| **HAProxy** | `443` (PC1), stats `8404` | TCP (TLS pass-through) / HTTP |
| **API Gateway** | `7979` (PC1) / `7980` (PC4) | HTTPS (private CA) / WebFlux |
| **Eureka Discovery Service** | `8761` (PC1) / `8762` (PC3) | HTTP / Eureka Server |
| **Aircraft Service** | `8081` / `8082` (range `8081 - 8090`) | HTTPS + mTLS / Spring Web / JPA / Redis / AMQP |
| **Airport Service** | `8091` / `8092` (range `8091 - 8100`) | HTTPS + mTLS / Spring Web / OpenCSV |
| **Keycloak** | `8180` (PC1, single instance) | HTTP / OAuth2 / OIDC |
| **Flight Operations Service** | `8111` / `8112` (range `8111 - 8120`) | HTTPS + mTLS / Spring Web / JPA |
| **Maintenance Service** | `8121` / `8122` (range `8121 - 8130`) | HTTPS + mTLS / Spring Web / JPA / Redis / AMQP |
| **Route Service** | `8131` / `8132` (range `8131 - 8140`) | HTTPS + mTLS / Spring Web / JPA |
| **PostgreSQL** | `5432` (PC5) | JDBC |
| **RabbitMQ** | `5671`, `5675` (PC5), `5676` (PC3); metrics `15691`, `15693` (PC5), `15694` (PC3) | AMQPS (TLS + client certificate; plain `5672` disabled); metrics HTTPS + client certificate |
| **Redis** | `6379 - 6393` (3 nodes per service) | Redis cluster |
| **Prometheus** | `9090` (PC1) | HTTP |
| **Grafana** | `3000` (PC1) | HTTP |
| **Jaeger** | `16686` UI, `4317` / `4318` OTLP (PC1) | HTTP / OTLP |
| **Loki** | `3100` (PC1) | HTTP / OTLP |

Placement of every container per PC: `global-network-and-ports.md`, section 3.

---

## 5. Individual Microservice Documentation

For specific component-level architecture, REST API endpoints, sequence diagrams, and domain implementation details, refer to each microservice's local `docs/` directory:

* 📄 [Flight Operations Service Documentation](../flight-service/docs/README.md)
* 📄 [Aircraft Service Documentation](../aircraft-service/docs/README.md)
* 📄 [Airport Service Documentation](../airport-service/docs/README.md)
* 📄 [Maintenance Service Documentation](../maintenance-service/docs/README.md)
* 📄 [Route Service Documentation](../route-service/docs/README.md)
* 📄 [API Gateway Documentation](../APIgateway/docs/README.md)
* 📄 [Discovery Service Documentation](../discovery-service/docs/README.md)

---

## 6. Target Documentation Checklist for Final Delivery

To ensure a complete and successful project submission, the root `/docs/` folder should contain the following items by final delivery:

- [x] **C4 Level 1 — System Context Diagram** (`.puml` + `.png`)
- [x] **C4 Level 2 — Container Diagram** (`.puml` + `.png`)
- [x] **UML Logical View — Level 1** (`.puml`) showing system component interfaces (*Lollipop / Socket*), `<<instance>>` clones and peer-to-peer forwarding.
- [x] **Physical View — Deployment Diagram** (`.puml`) showing the containers per PC, ports and multiple instances per component.
- [x] **Data Architecture — CQRS** (`data-architecture-cqrs.md` + `cqrs-data-flow.puml`) with the PostgreSQL decision, the Redis read model and the RabbitMQ synchronisation.
- [x] **Domain Model (DDD) — UML Class Diagram** (`.puml`) with aggregates, entities and value objects per bounded context.
- [x] **Master Network & Security Topology Document** (`global-network-and-ports.md`) detailing the HAProxy entry point, PC distribution, JWT authentication flow, Eureka load balancing, and port allocations.
- [x] **mTLS, Certificate Management and Secrets** (`security-mtls-and-secrets.md`) with ADR-009 (mTLS in the application vs service mesh) and ADR-010 (Kubernetes Secrets vs Vault).
- [x] **Observability — Tracing, Centralized Logs and RGPD** (`observability-tracing-and-logs.md`) with ADR-011 (Jaeger + Loki vs ELK/Zipkin, 100% sampling).
- [x] **Failure Experiments** (`failure-experiments.md`): one participant and RabbitMQ (variant F1) stopped with Sagas in progress, with scripts, logs and captures.
- [x] **Quality Evaluation, ISO/IEC 25010** (`quality-evaluation-iso25010.md`): scenarios for reliability, compatibility, security and performance efficiency, with measured results.
- [x] **ADR Index and Template** (`adr/`) with authors, and the RGPD decision (ADR-017).
- [x] **Global Postman Integration Test Collection** (`postman/AISafe-Global-System.postman_collection.json`) featuring end-to-end user journeys across all microservices.

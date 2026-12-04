# Auth Service (`auth-service`) — Technical Documentation

> **Replaced by Keycloak (iteration 3, issue #58).** `auth-service` is no longer part of the Maven build, `docker-compose.yml`, the API Gateway routes, CI or CD. Users, roles and tokens now come from Keycloak (realm `aisafe`, `keycloak/realm-aisafe.json`). See [`ADR-005`](../../docs/architecture/decisions/ADR-005-keycloak-replaces-auth-service.md) and [`docs/security-access-matrix.md`](../../docs/security-access-matrix.md). The rest of this folder describes the old service as it was implemented, for reference.

This folder documents the behavior that is currently implemented in code for the `auth-service` microservice.

---

## 1. Scope and Responsibilities

The service is a Spring Boot microservice that authenticates company collaborators and issues JWTs that the API Gateway validates for every other service.

Current implemented responsibilities:

* Authenticate a collaborator by username and password (BCrypt) and return a signed JWT.
* Store collaborators and their roles (`ADMIN`, `ATCC`, `BACKOFFICE`, `MAINTENANCE_TECHNICIAN`, `MAINTENANCE_SUPERVISOR`).
* Seed five collaborators, one per role.
* Return standardized API errors via `GlobalExceptionHandler`.

Important implementation notes:

* Invalid credentials return `409 Conflict` (`InvalidCredentialsException` extends `DomainException`), not `401`.
* The JWT `sub` claim is the collaborator's `collaboratorId` (UUID), not the username; the gateway forwards it as `X-User-Name`.
* Roles are put in the token. Only `aircraft-service` enforces them; the other business services declare `@PreAuthorize` roles that are not evaluated (see `security-and-authorization.md`, section 4).
* There are no endpoints to register, list or change collaborators.
* `JwtAuthenticationFilter` is not added to the `SecurityFilterChain`, and the H2 console and Swagger UI are blocked by the chain (see `security-and-authorization.md`, section 2).

---

## 2. Runtime and Configuration

| Resource / Parameter | Current Value | Description |
| :--- | :--- | :--- |
| Service Port | `8101` (instance 1, PC2), `8102` (instance 2, PC3) | `server.port`, overridden by `SERVER_PORT` in `docker-compose.yml` |
| API Prefix | `/api/auth` | Base mapping in `AuthController` |
| Database | SQLite file | `jdbc:sqlite:/data/auth.db`; each instance mounts its own folder (`./data/auth-service-1`, `./data/auth-service-2`), so each has its own copy of the seeded users |
| Profiles | `test` (CI), `docker` (set in `docker-compose.yml`) | `application-test.properties`: SQLite file `auth.db` in the working directory and Eureka on `localhost:8761`. There is no `application-docker.properties`, so `docker` changes nothing. A generated `auth-service/auth.db` is committed in the repository |
| Schema Strategy | `update` | `spring.jpa.hibernate.ddl-auto` |
| OpenAPI Docs / Swagger UI | `/api/docs`, `/api/swagger-ui` | Configured, but require authentication (blocked) |
| JWT Secret | `security.jwt.secret` | 49-byte HMAC key (signs with `HS384`) |
| JWT Expiration | `3600000` ms (1 hour) | `security.jwt.expiration-ms` |
| Service Registry | `${EUREKA_URL_1},${EUREKA_URL_2}` | Both discovery nodes (`prefer-ip-address=true`); registers with `${IP_PC<n>}` as its address |

API Gateway routing (clients call HAProxy at `https://192.168.137.1`, which forwards to one of the two gateways):

* `/api/auth/**` is routed to `lb://auth-service` without the `JwtAuthentication` filter, so login is public.
* `/api/welcome` is not under `/api/auth` and is only reachable directly on the service port.

---

## 3. Documentation Index

This `docs/` directory is organized as follows:

* `api-specification.md`: Real API contract implemented by the controllers.
* `security-and-authorization.md`: Token format, security filter chain, gateway validation, and role usage.
* `architecture/architecture-c4-level3.md`: Component-level architecture aligned with current classes.
* `architecture/architecture-c4-level3.puml`: PlantUML source of the architecture diagram.
* `sequence-diagrams/README.md`: Dynamic behavior narrative for login and authenticated requests.
* `sequence-diagrams/scenario-1-login.puml`: Sequence for `POST /api/auth/login`.
* `sequence-diagrams/scenario-2-authenticated-request.puml`: Sequence for a request to another service using the issued token.

---

## 4. Quick Start

Run locally:

```bash
./mvnw spring-boot:run
```

Log in through the gateway:

```bash
curl -k -X POST https://192.168.137.1/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"username": "technician", "password": "technician123"}'
```

Use the returned token on any other route:

```bash
curl -k -H "Authorization: Bearer <token>" https://192.168.137.1/api/maintenance/templates
```

Seeded collaborators:

| Username | Password | Role |
| :--- | :--- | :--- |
| `admin` | `admin123` | `ADMIN` |
| `atcc` | `atcc123` | `ATCC` |
| `backoffice` | `backoffice123` | `BACKOFFICE` |
| `technician` | `technician123` | `MAINTENANCE_TECHNICIAN` |
| `supervisor` | `supervisor123` | `MAINTENANCE_SUPERVISOR` |

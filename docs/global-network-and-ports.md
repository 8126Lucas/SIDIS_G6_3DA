# AISafe Flight Management System — Network Topology, Port Mappings & Security Architecture

This document describes the network topology, port allocation, distribution over the five PCs, service discovery, routing and security of the **AISafe Flight Management System**, as implemented in iteration 3 (WP4 #58: Keycloak).

---

## 1. Network Architecture Overview

Clients call the system only through **HAProxy** on PC1 (`https://192.168.137.1`, port `443`). HAProxy forwards each TLS connection, without decrypting it, to one of the two **API Gateway** instances (`7979` on PC1, `7980` on PC4). The gateway validates the JWT issued by **Keycloak** and routes the request by path prefix to a business service, resolved through the **Eureka Discovery Service** (two peer nodes). Every service runs two instances on different PCs; they register in Eureka with their PC's IP, so any gateway or service can reach any instance.

Business services call each other over HTTP, also through Eureka, with a service token obtained from Keycloak (Client Credentials). Every service validates the JWT of every request itself (OAuth2 resource server), so a direct call to a service port without a valid token gets `401`. The five business services with data of their own use PostgreSQL, RabbitMQ and a Redis cluster (see [`data-architecture-cqrs.md`](data-architecture-cqrs.md)).

---

## 2. Entry Point — HAProxy

Configuration: `haproxy.cfg` (image `haproxy:2.8-alpine`, profile `pc1`).

| Frontend | Port | Mode | What it does |
| :--- | :--- | :--- | :--- |
| `api_gateway_front` | `443` | TCP | Sends every connection to `api_gateway_back`. |
| `stats` | `8404` | HTTP | Live dashboard at `http://192.168.137.1:8404/stats` (refresh every 2 s). |

`api_gateway_back` balances with `roundrobin` between `gateway1` (`${IP_PC1}:7979`) and `gateway2` (`${IP_PC4}:7980`). Both servers have `check`, so HAProxy probes them with TCP connections and stops sending traffic to a gateway that does not answer (failover).

Because HAProxy works in TCP mode, TLS ends at the gateway: clients still receive the gateway's self-signed certificate (`sidis-keystore.p12`) and must accept it (`-k` in Newman, SSL verification off in Postman). The client no longer chooses a gateway port: every request goes to `https://192.168.137.1/...`.

The stats page in `haproxy.cfg` has no `stats auth` line, so it does not ask for credentials.

---

## 3. Distribution over the PCs

`docker-compose.yml` assigns each container to a profile; each PC starts its own with `docker compose --profile pc<n> up -d`.

| PC | Application containers | Infrastructure containers |
| :--- | :--- | :--- |
| **PC1** (`192.168.137.1`) | `discovery-node1`, `api-gateway-1` | `keycloak`, `haproxy`, `prometheus`, `redis-aircraft-1`, `redis-maintenance-1` |
| **PC2** | `aircraft-service-1`, `maintenance-service-1` | `redis-aircraft-2`, `redis-maintenance-2` |
| **PC3** | `discovery-node2`, `airport-service-1`, `maintenance-service-2` | `rabbitmq-3`, `redis-aircraft-3`, `redis-maintenance-3` |
| **PC4** | `api-gateway-2`, `airport-service-2`, `flight-service-1`, `route-service-1` | `redis-airport-1`, `redis-flight-1`, `redis-route-1` |
| **PC5** | `aircraft-service-2`, `flight-service-2`, `route-service-2` | `postgresql-1`, `rabbitmq-1`, `rabbitmq-2`, `redis-airport-2/3`, `redis-flight-2/3`, `redis-route-2/3` |

The table in the root `README.md` ("PC Workload Distribution") follows these profiles.

### 3.1. Variables each PC must define

`.env` (copy of `.env.example`, never committed) holds every variable below:

| Variable | Meaning |
| :--- | :--- |
| `IP_PC1` … `IP_PC5` | LAN IP of each PC. Used as `EUREKA_INSTANCE_IP_ADDRESS`, in the instance ids, and in the PostgreSQL, RabbitMQ and Redis addresses. |
| `EUREKA_URL_1`, `EUREKA_URL_2` | URLs of the two Eureka nodes (`http://<IP_PC1>:8761/eureka/`, `http://<IP_PC3>:8762/eureka/`). |
| `KEYCLOAK_ADMIN_USER`, `KEYCLOAK_ADMIN_PASSWORD` | Keycloak admin console account (PC1 only). |
| `<SERVICE>_SERVICE_CLIENT_SECRET` (×5) | Secret of each service's confidential client. Keycloak (PC1) and the service's PC must have the same value. |
| `AISAFE_ADMIN/PLANNER/ENGINEER/AUDITOR_PASSWORD` | Passwords of the seed users of realm `aisafe` (PC1; also used by Newman and the E2E tests). |

Every business service and gateway container also gets `KEYCLOAK_ISSUER_URI=http://${IP_PC1}:8180/realms/aisafe` from `docker-compose.yml`.

Every business container also sets `SPRING_PROFILES_ACTIVE=docker`. That profile holds the Redis cluster nodes (`application-docker.properties`); without it the services use a single Redis on `localhost:6379` (see `data-architecture-cqrs.md`, section 5).

---

## 4. Port Allocation Matrix

### 4.1. Application

| Component | `spring.application.name` | Instance 1 | Instance 2 | Reserved range | Protocol |
| :--- | :--- | :--- | :--- | :--- | :--- |
| HAProxy | — | `443` (PC1) | — | — | TCP (TLS pass-through) |
| Discovery Service | `discovery-service` | `8761` (PC1) | `8762` (PC3) | `8761 - 8762` | HTTP |
| API Gateway | `APIgateway` | `7979` (PC1) | `7980` (PC4) | `7979 - 7980` | HTTPS |
| Aircraft Service | `aircraft-service` | `8081` (PC2) | `8082` (PC5) | `8081 - 8090` | HTTP |
| Airport Service | `airport-service` | `8091` (PC3) | `8092` (PC4) | `8091 - 8100` | HTTP |
| Flight Service | `flight-service` | `8111` (PC4) | `8112` (PC5) | `8111 - 8120` | HTTP |
| Maintenance Service | `maintenance-service` | `8121` (PC2) | `8122` (PC3) | `8121 - 8130` | HTTP |
| Route Service | `route-service` | `8131` (PC4) | `8132` (PC5) | `8131 - 8140` | HTTP |

The services' ports are published on their PC, so they can also be reached directly; they then need a valid Keycloak token like any call through the gateway (`401` without one). The range `8101 - 8110` (old `auth-service`) is free.

### 4.2. Infrastructure

| Component | Host ports | PC |
| :--- | :--- | :--- |
| PostgreSQL (`postgresql-1`) | `5432` | PC5 |
| RabbitMQ AMQP / management | `5672` / `15672`, `5673` / `15673` | PC5 |
| RabbitMQ AMQP / management | `5674` / `15674` | PC3 |
| Redis aircraft | `6379`, `6380`, `6381` | PC1, PC2, PC3 |
| Redis maintenance | `6382`, `6383`, `6384` | PC1, PC2, PC3 |
| Redis airport | `6385`, `6386`, `6387` | PC4, PC5, PC5 |
| Redis flight | `6388`, `6389`, `6390` | PC4, PC5, PC5 |
| Redis route | `6391`, `6392`, `6393` | PC4, PC5, PC5 |
| Keycloak (OIDC, admin console) | `8180` | PC1 |
| HAProxy stats | `8404` | PC1 |
| Prometheus | `9090` | PC1 |

---

## 5. API Gateway Routing

| Path Prefix | Target | JWT Required |
| :--- | :--- | :--- |
| `/api/hangar/**`, `/api/catalog/**` | `lb://aircraft-service` | Yes |
| `/api/airports/**` | `lb://airport-service` | Yes |
| `/api/flights/**` | `lb://flight-service` | Yes |
| `/api/maintenance/**` | `lb://maintenance-service` | Yes |
| `/api/routes/**` | `lb://route-service` | Yes |

All six routes use the `spring.cloud.gateway.server.webflux.routes[n]` keys. The `test` profile (`application-test.properties`) repeats the same routes with Eureka on `http://localhost:8761/eureka/`, for CI.

Details: [`APIgateway/docs/routing-and-security.md`](../APIgateway/docs/routing-and-security.md).

---

## 6. Service Discovery and Load Balancing

1. **Registration:** every instance registers with Eureka on startup with `prefer-ip-address=true`, `EUREKA_INSTANCE_IP_ADDRESS=${IP_PC<n>}` and an instance id `<ip>:<service>:<port>`, so two instances of the same service on different PCs are kept apart. Heartbeat every 30 seconds, lease expires after 90 seconds.
2. **Nodes:** `discovery-node1` (PC1, `8761`) uses `EUREKA_URL_2` as its peer and `discovery-node2` (PC3, `8762`) uses `EUREKA_URL_1`, so they replicate their registries. Every other component lists both nodes (`${EUREKA_URL_1},${EUREKA_URL_2}`).
3. **Load balancing:** HAProxy spreads clients over the two gateways; the gateway (`lb://`) and the `@LoadBalanced` `RestClient` of each service spread calls over the registered instances of the target service (round robin).

Details and known replication limits: [`discovery-service/docs/registry-topology.md`](../discovery-service/docs/registry-topology.md).

---

## 7. Security Model

Decisions: [ADR-005 (Keycloak replaces auth-service)](architecture/decisions/ADR-005-keycloak-replaces-auth-service.md) and [ADR-006 (user token vs service token)](architecture/decisions/ADR-006-user-token-vs-service-token.md). Role × endpoint: [`security-access-matrix.md`](security-access-matrix.md).

### 7.1. Authentication Flow (OAuth2 / OIDC)

1. The client asks **Keycloak** (PC1, `http://<IP_PC1>:8180/realms/aisafe/protocol/openid-connect/token`) for a token with the public client `aisafe-web` (password grant for Postman/Newman/E2E; authorization code + PKCE is also enabled).
2. Keycloak returns an RS256 access token valid for **5 minutes** with `iss=http://<IP_PC1>:8180/realms/aisafe` (fixed by `KC_HOSTNAME`), `aud` = the five business services, `preferred_username` and `realm_access.roles`.
3. The client sends `Authorization: Bearer <token>` to HAProxy, which hands the connection to a gateway.
4. The gateway (OAuth2 resource server, `GatewaySecurityConfig`) checks signature (realm JWKS), issuer and expiry and answers `401` otherwise; it forwards the request with the same `Authorization` header.
5. The business service validates the token again (`JwtDecoderConfig`): signature, `exp`/`nbf`, issuer and that `aud` contains its own client id (`401` otherwise). `KeycloakJwtConverter` maps the realm roles to `ROLE_*` and `@PreAuthorize` checks the role of the endpoint (`403` otherwise).

There is no shared secret: the gateway and services only fetch Keycloak's public keys (cached), so a direct call to a service port without a valid token gets `401`. The old `X-Gateway-Secret` header and the `/api/auth/login` route no longer exist.

### 7.2. Roles

| Role | Seed user | Replaces |
| :--- | :--- | :--- |
| `ADMIN` | `admin` | `BACKOFFICE` (every endpoint) |
| `FLIGHT_PLANNER` | `planner` | `ATCC` |
| `MAINTENANCE_ENGINEER` | `engineer` | `MAINTENANCE_TECHNICIAN`, `MAINTENANCE_SUPERVISOR` |
| `AUDITOR` | `auditor` | new: read-only, every `GET` |
| `SERVICE` | `service-account-<client>` | used only by Client Credentials tokens |

Passwords come from `AISAFE_<USER>_PASSWORD` (`.env`). All five business services enforce the roles (`@EnableMethodSecurity` + the converter above); a denied rule answers `403` in every service.

### 7.3. Calls between services

Each business service has a confidential client in the realm (same name as the service) and gets a **service token** with Client Credentials (`ServiceTokenProvider`, cached until it expires). `ServiceTokenInterceptor` adds it to every call made with the load-balanced `RestClient`, unless the request already carries an `Authorization` header: `PeerForwarder` relays the **user's** token to another instance of the same service. Service tokens have only the `SERVICE` role and only the audiences of the services that client calls; the endpoints those calls use accept `SERVICE` (list in ADR-006).

Asynchronous messages carry no token. `flight-service` and `aircraft-service` add the authenticated user to every published RabbitMQ message in the `x-principal` header (`PrincipalPropagation`), for the Saga consumers and the event store.

### 7.4. Test profile

The `test` profile no longer relaxes security: CI starts a Keycloak container with the same realm and the services validate its tokens (`KEYCLOAK_ISSUER_URI` defaults to `http://localhost:8180/realms/aisafe`).

---

## 8. Inter-Service Communication

### 8.1. Synchronous (HTTP)

All calls go through a shared `@LoadBalanced` `RestClient` (2-second connect and read timeouts). `ServiceTokenInterceptor` adds the calling service's Keycloak service token (section 7.3).

| Caller | Callee | Calls | Purpose |
| :--- | :--- | :--- | :--- |
| `flight-service` | `aircraft-service` | `GET /api/hangar/aircraft/{reg}`, `GET /api/catalog/{model}` | Aircraft status, range and capacity when scheduling |
| `flight-service` | `route-service` | `GET /api/routes/{id}`, `PATCH /api/routes/{id}` | Route checks and usage counter |
| `flight-service` | `airport-service` | `GET /api/airports/{iata}` | Airport status |
| `route-service` | `airport-service` | `GET /api/airports/{iata}` | Airport status and location when creating or changing a route |
| `airport-service` | `route-service` | `GET /api/routes` | Routes of an airport, busiest airports |
| `aircraft-service` | `route-service` | `GET /api/routes`, `GET /api/routes/{id}` | Compatible routes, fuel per route |
| `aircraft-service` | `flight-service` | `GET /api/flights`, `GET /api/flights/aircraft/{reg}` | Model rankings, fuel per route, utilization view |
| `maintenance-service` | `aircraft-service` | `GET /api/hangar/aircraft/{reg}`, `GET /api/hangar/aircraft?size=1000` | Aircraft checks, model names, alerts |

Retries: `aircraft-service` and `maintenance-service` retry failed calls up to 3 times (`@EnableRetry`). `airport-service`, `flight-service` and `route-service` have `@Retryable` annotations but no `@EnableRetry`, so they do not retry. There is no circuit breaker.

### 8.2. Asynchronous (RabbitMQ)

Each of the five services with a database uses RabbitMQ inside itself, to project its writes into Redis (CQRS). No event crosses service boundaries. Exchanges, queues and routing keys: [`data-architecture-cqrs.md`](data-architecture-cqrs.md), section 4.2.

---

## 9. Monitoring

`prometheus` (PC1, `9090`, `prometheus.yml`) discovers its targets in Eureka (`http://discovery-node1:8761/eureka`) and scrapes `/actuator/prometheus` every 15 seconds, using HTTPS for the gateways. All eight modules include `micrometer-registry-prometheus` and expose `/actuator/prometheus`, `/actuator/health` and `/actuator/info`; these three paths are public in the gateway and in the five business services (no token needed).

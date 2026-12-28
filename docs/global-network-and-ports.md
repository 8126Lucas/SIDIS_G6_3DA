# AISafe Flight Management System — Network Topology, Port Mappings & Security Architecture

This document describes the network topology, port allocation, distribution over the five PCs, service discovery, routing and security of the **AISafe Flight Management System**, as implemented in iteration 3 (WP4 #58: Keycloak), with internal gRPC communication (#48) and mTLS with a private CA, RabbitMQ over TLS and secrets outside Git (WP4 #59).

---

## 1. Network Architecture Overview

Clients call the system only through **HAProxy** on PC1 (`https://192.168.137.1`, port `443`). HAProxy forwards each TLS connection, without decrypting it, to one of the two **API Gateway** instances (`7979` on PC1, `7980` on PC4). The gateway validates the JWT issued by **Keycloak** and routes the request by path prefix to a business service, resolved through the **Eureka Discovery Service** (two peer nodes). Every service runs two instances on different PCs; they register in Eureka with their PC's IP, so any gateway or service can reach any instance.

Business services call each other over HTTP and gRPC, also through Eureka, with a service token obtained from Keycloak (Client Credentials). Every service validates the JWT of every request itself (OAuth2 resource server on HTTP and `JwtGrpcServerInterceptor` on gRPC), so a direct call to a service port without a valid token is rejected (`401` on HTTP, `UNAUTHENTICATED` on gRPC). With the `mtls` profile (every container in `docker-compose.yml`), these connections and the ones to RabbitMQ also use **mutual TLS** with certificates of the group's private CA, so a caller without such a certificate is refused before the token is even read (section 7.5 and [`security-mtls-and-secrets.md`](security-mtls-and-secrets.md)). The five business services with data of their own use PostgreSQL, RabbitMQ and a Redis cluster (see [`data-architecture-cqrs.md`](data-architecture-cqrs.md)).

---

## 2. Entry Point — HAProxy

Configuration: `haproxy.cfg` (image `haproxy:2.8-alpine`, profile `pc1`).

| Frontend            | Port   | Mode | What it does                                                             |
|:--------------------|:-------|:-----|:-------------------------------------------------------------------------|
| `api_gateway_front` | `443`  | TCP  | Sends every connection to `api_gateway_back`.                            |
| `stats`             | `8404` | HTTP | Live dashboard at `http://192.168.137.1:8404/stats` (refresh every 2 s). |

`api_gateway_back` balances with `roundrobin` between `gateway1` (`${IP_PC1}:7979`) and `gateway2` (`${IP_PC4}:7980`). Both servers have `check`, so HAProxy probes them with TCP connections and stops sending traffic to a gateway that does not answer (failover).

Because HAProxy works in TCP mode, TLS ends at the gateway: clients receive the gateway's certificate, issued by the group's private CA (`pki/out/api-gateway`), and must either trust `pki/out/ca/ca.crt` or turn verification off (`-k` in Newman, SSL verification off in Postman). The gateway does not ask clients for a certificate. The client no longer chooses a gateway port: every request goes to `https://192.168.137.1/...`.

The stats page in `haproxy.cfg` has no `stats auth` line, so it does not ask for credentials.

---

## 3. Distribution over the PCs

`docker-compose.yml` assigns each container to a profile; each PC starts its own with `docker compose --profile pc<n> up -d`.

| PC                        | Application containers                                                      | Infrastructure containers                                                                              |
|:--------------------------|:----------------------------------------------------------------------------|:-------------------------------------------------------------------------------------------------------|
| **PC1** (`192.168.137.1`) | `discovery-node1`, `api-gateway-1`                                          | `keycloak`, `haproxy`, `prometheus`, `grafana`, `jaeger`, `loki`, `redis-aircraft-1`, `redis-maintenance-1` |
| **PC2**                   | `aircraft-service-1`, `maintenance-service-1`                               | `redis-aircraft-2`, `redis-maintenance-2`                                                              |
| **PC3**                   | `discovery-node2`, `airport-service-1`, `maintenance-service-2`             | `rabbitmq-3`, `redis-aircraft-3`, `redis-maintenance-3`                                                |
| **PC4**                   | `api-gateway-2`, `airport-service-2`, `flight-service-1`, `route-service-1` | `redis-airport-1`, `redis-flight-1`, `redis-route-1`                                                   |
| **PC5**                   | `aircraft-service-2`, `flight-service-2`, `route-service-2`                 | `postgresql-1`, `rabbitmq-1`, `rabbitmq-2`, `redis-airport-2/3`, `redis-flight-2/3`, `redis-route-2/3` |

The table in the root `README.md` ("PC Workload Distribution") follows these profiles.

### 3.1. Variables each PC must define

`.env` (copy of `.env.example`, never committed) holds every variable below:

| Variable                                         | Meaning                                                                                                                            |
|:-------------------------------------------------|:-----------------------------------------------------------------------------------------------------------------------------------|
| `IP_PC1` … `IP_PC5`                              | LAN IP of each PC. Used as `EUREKA_INSTANCE_IP_ADDRESS`, in the instance ids, and in the PostgreSQL, RabbitMQ and Redis addresses. |
| `EUREKA_URL_1`, `EUREKA_URL_2`                   | URLs of the two Eureka nodes (`http://<IP_PC1>:8761/eureka/`, `http://<IP_PC3>:8762/eureka/`).                                     |
| `KEYCLOAK_ADMIN_USER`, `KEYCLOAK_ADMIN_PASSWORD` | Keycloak admin console account (PC1 only).                                                                                         |
| `<SERVICE>_SERVICE_CLIENT_SECRET` (×5)           | Secret of each service's confidential client. Keycloak (PC1) and the service's PC must have the same value.                        |
| `AISAFE_ADMIN/PLANNER/ENGINEER/AUDITOR_PASSWORD` | Passwords of the seed users of realm `aisafe` (PC1; also used by Newman and the E2E tests).                                        |
| `PKI_STORE_PASSWORD`                             | Password of the keystores and truststore in `pki/out/`. Same value on every PC (they share the copied files).                      |
| `DB_USERNAME`, `DB_PASSWORD`                     | PostgreSQL account, used by the `postgresql-1` container and the five services (no default in the code).                          |
| `RABBITMQ_USERNAME`, `RABBITMQ_PASSWORD`, `RABBITMQ_ERLANG_COOKIE` | Account created by the three RabbitMQ containers and used by the five services; Erlang cookie of the nodes.       |

Besides `.env`, every PC needs the same `pki/out/` folder, generated once by `pki/generate-certs.sh` and copied to the others (see [`security-mtls-and-secrets.md`](security-mtls-and-secrets.md), section 3.1).

Every business service and gateway container also gets `KEYCLOAK_ISSUER_URI=http://${IP_PC1}:8180/realms/aisafe` from `docker-compose.yml`.

Every business container also sets `SPRING_PROFILES_ACTIVE=docker,mtls` (gateways: `mtls`). The `mtls` profile turns on HTTPS with client certificates, gRPC over TLS and AMQPS (section 7.5). The `docker` profile holds the Redis cluster nodes (`application-docker.properties`); without it the services use a single Redis on `localhost:6379` (see `data-architecture-cqrs.md`, section 5).

---

## 4. Port Allocation Matrix

### 4.1. Application

| Component               | `spring.application.name` | Instance 1   | Instance 2   | Reserved range  | Protocol               |
|:------------------------|:--------------------------|:-------------|:-------------|:----------------|:-----------------------|
| HAProxy                 | —                         | `443` (PC1)  | —            | —               | TCP (TLS pass-through) |
| Discovery Service       | `discovery-service`       | `8761` (PC1) | `8762` (PC3) | `8761 - 8762`   | HTTP                   |
| API Gateway             | `APIgateway`              | `7979` (PC1) | `7980` (PC4) | `7979 - 7980`   | HTTPS (TLS)            |
| Aircraft Service        | `aircraft-service`        | `8081` (PC2) | `8082` (PC5) | `8081 - 8090`   | HTTPS + mTLS           |
| Aircraft Service (gRPC) | `aircraft-service`        | `10081`      | `10082`      | `10081 - 10090` | gRPC over mTLS         |
| Airport Service         | `airport-service`         | `8091` (PC3) | `8092` (PC4) | `8091 - 8100`   | HTTPS + mTLS           |
| Flight Service          | `flight-service`          | `8111` (PC4) | `8112` (PC5) | `8111 - 8120`   | HTTPS + mTLS           |
| Maintenance Service     | `maintenance-service`     | `8121` (PC2) | `8122` (PC3) | `8121 - 8130`   | HTTPS + mTLS           |
| Route Service           | `route-service`           | `8131` (PC4) | `8132` (PC5) | `8131 - 8140`   | HTTPS + mTLS           |
| Route Service (gRPC)    | `route-service`           | `10131`      | `10132`      | `10131 - 10140` | gRPC over mTLS         |

The services' HTTP ports are published on their PC, so they can also be reached directly; with the `mtls` profile the caller then needs a client certificate of the group's CA (otherwise the TLS handshake is refused, and plain `http://` gets `400`) and a valid Keycloak token (`401` without one). The standalone Netty gRPC servers listen on `grpc.server.port` (`10081` for `aircraft-service`, `10131` for `route-service`; `maintenance-service` also sets `10121` but only acts as a client) and publish it via `eureka.instance.metadata-map.grpc.port`. The range `8101 - 8110` (old `auth-service`) is free.

### 4.2. Infrastructure

| Component | Host ports | PC |
| :--- | :--- | :--- |
| PostgreSQL (`postgresql-1`) | `5432` | PC5 |
| RabbitMQ AMQPS (TLS) / management / metrics (HTTPS) | `5671` / `15672` / `15691` (`rabbitmq-1`), `5675` / `15673` / `15693` (`rabbitmq-2`) | PC5 |
| RabbitMQ AMQPS (TLS) / management / metrics (HTTPS) | `5676` / `15674` / `15694` (`rabbitmq-3`) | PC3 |
| Redis aircraft | `6379`, `6380`, `6381` | PC1, PC2, PC3 |
| Redis maintenance | `6382`, `6383`, `6384` | PC1, PC2, PC3 |
| Redis airport | `6385`, `6386`, `6387` | PC4, PC5, PC5 |
| Redis flight | `6388`, `6389`, `6390` | PC4, PC5, PC5 |
| Redis route | `6391`, `6392`, `6393` | PC4, PC5, PC5 |
| Keycloak (OIDC, admin console) | `8180` | PC1 |
| HAProxy stats | `8404` | PC1 |
| Prometheus | `9090` | PC1 |
| Grafana | `3000` | PC1 |
| Jaeger UI / OTLP gRPC / OTLP HTTP | `16686` / `4317` / `4318` | PC1 |
| Loki (OTLP logs and query API) | `3100` | PC1 |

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

1. **Registration:** every instance registers with Eureka on startup with `prefer-ip-address=true`, `EUREKA_INSTANCE_IP_ADDRESS=${IP_PC<n>}` and an instance id `<ip>:<service>:<port>`, so two instances of the same service on different PCs are kept apart. Heartbeat every 30 seconds, lease expires after 90 seconds. Services exposing gRPC (`aircraft-service`, `route-service`) also publish `eureka.instance.metadata-map.grpc.port`.
2. **Nodes:** `discovery-node1` (PC1, `8761`) uses `EUREKA_URL_2` as its peer and `discovery-node2` (PC3, `8762`) uses `EUREKA_URL_1`, so they replicate their registries. Every other component lists both nodes (`${EUREKA_URL_1},${EUREKA_URL_2}`).
3. **Load balancing:** HAProxy spreads clients over the two gateways; the gateway (`lb://`) and the `@LoadBalanced` `RestClient` of each service spread HTTP calls over the registered instances of the target service (round robin). For gRPC calls, `EurekaGrpcChannelManager` queries `DiscoveryClient`, reads `grpc.port` from instance metadata, selects targets in round robin, and caches reusable `ManagedChannel` instances per `host:port`.
4. **Secure registration:** with the `mtls` profile every instance registers with `secure-port-enabled=true` and `non-secure-port-enabled=false`, so the gateway, the `RestClient` and Prometheus build `https://<ip>:<port>` URLs. The address is the PC's IP, which is why the IPs are in the certificates' SANs (section 7.5).

Details and known replication limits: [`discovery-service/docs/registry-topology.md`](../discovery-service/docs/registry-topology.md).

---

## 7. Security Model

Decisions: [ADR-005 (Keycloak replaces auth-service)](architecture/decisions/ADR-005-keycloak-replaces-auth-service.md), [ADR-006 (user token vs service token)](architecture/decisions/ADR-006-user-token-vs-service-token.md), [ADR-008 (gRPC internal communication)](architecture/decisions/ADR-008-grpc-internal-communication.md), [ADR-009 (mTLS in the application vs service mesh)](architecture/decisions/ADR-009-mtls-in-application-vs-service-mesh.md) and [ADR-010 (Kubernetes Secrets vs Vault)](architecture/decisions/ADR-010-kubernetes-secrets-vs-vault.md). Role × endpoint: [`security-access-matrix.md`](security-access-matrix.md).

### 7.1. Authentication Flow (OAuth2 / OIDC)

1. The client asks **Keycloak** (PC1, `http://<IP_PC1>:8180/realms/aisafe/protocol/openid-connect/token`) for a token with the public client `aisafe-web` (password grant for Postman/Newman/E2E; authorization code + PKCE is also enabled).
2. Keycloak returns an RS256 access token valid for **5 minutes** with `iss=http://<IP_PC1>:8180/realms/aisafe` (fixed by `KC_HOSTNAME`), `aud` = the five business services, `preferred_username` and `realm_access.roles`.
3. The client sends `Authorization: Bearer <token>` to HAProxy, which hands the connection to a gateway.
4. The gateway (OAuth2 resource server, `GatewaySecurityConfig`) checks signature (realm JWKS), issuer and expiry and answers `401` otherwise; it forwards the request with the same `Authorization` header, over mTLS with its own certificate (section 7.5).
5. The business service validates the token again (`JwtDecoderConfig`): signature, `exp`/`nbf`, issuer and that `aud` contains its own client id (`401` otherwise). `KeycloakJwtConverter` maps the realm roles to `ROLE_*` and `@PreAuthorize` checks the role of the endpoint (`403` otherwise).

There is no shared secret: the gateway and services only fetch Keycloak's public keys (cached). The old `X-Gateway-Secret` header and the `/api/auth/login` route no longer exist.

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

Each business service has a confidential client in the realm (same name as the service) and gets a **service token** with Client Credentials (`ServiceTokenProvider`, cached until it expires). `ServiceTokenInterceptor` adds it to every call made with the load-balanced `RestClient`, unless the request already carries an `Authorization` header: `PeerForwarder` relays the **user's** token to another instance of the same service. On gRPC, `BearerTokenClientInterceptor` sends the service token in the `authorization` metadata and `JwtGrpcServerInterceptor` requires `ROLE_SERVICE` (ADR-008). Service tokens have only the `SERVICE` role and only the audiences of the services that client calls; the endpoints those calls use accept `SERVICE` (list in ADR-006).

Asynchronous messages carry no token. `flight-service` and `aircraft-service` add the authenticated user to every published RabbitMQ message in the `x-principal` header (`PrincipalPropagation`), for the Saga consumers and the event store.

### 7.4. Test profile

The `test` profile does not relax the token checks: CI starts a Keycloak container with the same realm and the services validate its tokens (`KEYCLOAK_ISSUER_URI` defaults to `http://localhost:8180/realms/aisafe`). It does not enable `mtls`, so in the CI end-to-end jobs the services use plain HTTP and AMQP; mTLS is tested by the separate `mtls-tests` job ([`ci-cd-pipelines.md`](ci-cd-pipelines.md)).

### 7.5. Transport security: mTLS with a private CA

Details, procedures and tests: [`security-mtls-and-secrets.md`](security-mtls-and-secrets.md).

* **Private CA** (`pki/generate-certs.sh`, output `pki/out/`, never committed): CA valid 5 years, one certificate per component valid 1 year, with SANs for the Compose names, the Kubernetes Service names (`<c>.sidis.svc.cluster.local`), `localhost` and `IP_PC1..IP_PC5`. All five PCs must use the same `pki/out/` (generated once and copied).
* **Gateway and services** (profile `mtls`): one SSL bundle `internal` (own keystore + truststore with only the CA). Services accept only clients with a certificate of the CA (`server.ssl.client-auth=need`); the gateway presents its certificate to the services but does not ask clients for one.
* **gRPC:** server `TlsServerCredentials` with `ClientAuth.REQUIRE`, client `TlsChannelCredentials`, both from the same bundle.
* **RabbitMQ:** plain listener off (`listeners.tcp = none`), AMQPS on `5671` inside the containers (host ports `5671`, `5675`, `5676`), client certificate required (`verify_peer`, `fail_if_no_peer_cert`), TLS 1.3/1.2. The services verify the broker's hostname.
* **Prometheus:** scrapes the gateway, the services and the RabbitMQ metrics (`15691`, #61) over HTTPS with its own client certificate.
* **Still plain text:** Eureka, Keycloak (dev mode), PostgreSQL, Redis, RabbitMQ management (`15672 - 15674`) and HAProxy stats.

### 7.6. Secrets

No password, key or secret is stored in Git: every one comes from `.env` (variables in section 3.1, no default values in the code), and the CI job `secret-scan` (gitleaks) fails if one is committed. See [`security-mtls-and-secrets.md`](security-mtls-and-secrets.md), sections 5 and 6.

---

## 8. Inter-Service Communication

### 8.1. Synchronous (HTTPS and gRPC)

All REST calls go through a shared `@LoadBalanced` `RestClient` (900 ms connect and read timeouts, client certificate from the `internal` bundle with the `mtls` profile). `ServiceTokenInterceptor` adds the calling service's Keycloak service token (section 7.3).

| Caller | Callee | Calls | Purpose |
| :--- | :--- | :--- | :--- |
| `flight-service` | `aircraft-service` | `GET /api/hangar/aircraft/{reg}`, `GET /api/catalog/{model}` | Aircraft status, range and capacity when scheduling |
| `flight-service` | `route-service` | `GET /api/routes/{id}`, `PATCH /api/routes/{id}` | Route checks and usage counter |
| `flight-service` | `airport-service` | `GET /api/airports/{iata}` | Airport status |
| `route-service` | `airport-service` | `GET /api/airports/{iata}` | Airport status and location when creating or changing a route |
| `airport-service` | `route-service` | `GET /api/routes` | Routes of an airport, busiest airports |
| `aircraft-service` | `route-service` | gRPC `GetAllRoutes`, `GetRouteById` (other calls REST `GET /api/routes`) | Compatible routes, fuel per route |
| `aircraft-service` | `flight-service` | `GET /api/flights`, `GET /api/flights/aircraft/{reg}` | Model rankings, fuel per route, utilization view |
| `maintenance-service` | `aircraft-service` | gRPC `GetAircraftByRegistration` (list: REST `GET /api/hangar/aircraft?size=1000`) | Aircraft checks, model names, alerts |

gRPC calls (ADR-008) use `EurekaGrpcChannelManager` and, with `mtls`, TLS with the caller's certificate. Each attempt has a 900 ms deadline.

A [semaphore bulkhead](architecture/decisions/ADR-016-timeout-bulkhead-fallback.md) per destination and protocol limits concurrent calls. Saturation, an open circuit or a persistent dependency outage returns HTTP `503` with `ErrorDetails`.

Each domain service uses [Resilience4j circuit breakers](architecture/decisions/ADR-013-circuit-breakers.md) for outgoing REST and gRPC calls. The threshold is 45% over 16 calls. A transient read failure allows [one retry with jitter](architecture/decisions/ADR-015-retry-backoff-jitter.md). The circuit records only the final outcome.

### 8.2. Asynchronous (RabbitMQ)

Each of the five services with a database uses RabbitMQ to project its writes into Redis (CQRS); exchanges, queues and routing keys are in [`data-architecture-cqrs.md`](data-architecture-cqrs.md), section 4.2. `flight-service` also orchestrates the SFO Saga with commands and replies through RabbitMQ ([ADR-007](architecture/decisions/ADR-007-sfo-orchestrated-saga.md)). With `mtls`, every connection uses AMQPS with the service's certificate (section 7.5).

---

## 9. Monitoring

`prometheus` (PC1, `9090`, `prometheus.yml`) discovers its targets in Eureka (`http://discovery-node1:8761/eureka`) and scrapes `/actuator/prometheus` every 15 seconds. It uses HTTPS for the gateways and for every instance registered as secure (`__meta_eureka_app_instance_secure_port_enabled`), presenting its own certificate (`tls_config`: `ca.crt`, `prometheus.crt`, `prometheus.key` mounted from `pki/out/`). All eight modules include `micrometer-registry-prometheus` and expose `/actuator/prometheus`, `/actuator/health` and `/actuator/info`; these three paths need no token, but with `mtls` they still need a client certificate of the CA.

**Metrics, health checks, dashboards and alerts (#61):**
* Every service has the `/actuator/health/liveness` and `/actuator/health/readiness` groups; readiness of the five business services depends on PostgreSQL and RabbitMQ.
* Prometheus also scrapes the three RabbitMQ nodes (`rabbitmq-1:15691`, `rabbitmq-2:15693`, `rabbitmq-3:15694`, resolved through `extra_hosts`) and evaluates the alert rules of `deploy/helm/sidis/files/alerts/` every 15 seconds.
* Grafana loads the dashboards of `deploy/helm/sidis/files/dashboards/` (folder **SIDIS**).
* Details and runbook: [observability-metrics-and-alerts.md](observability-metrics-and-alerts.md).

**Tracing and logs (#60):**
* The gateway and the five business services send their spans to `jaeger` (`OTLP_TRACING_ENDPOINT=http://<IP_PC1>:4318/v1/traces`) and their logs to `loki` (`OTLP_LOGGING_ENDPOINT=http://<IP_PC1>:3100/otlp/v1/logs`), over plain HTTP.
* `grafana` (`3000`, admin account from `GF_SECURITY_USER`/`GF_SECURITY_PASSWORD`) has the Prometheus, Loki and Jaeger datasources (`grafana/provisioning/datasources`).
* Details, RGPD masking and retention: [observability-tracing-and-logs.md](observability-tracing-and-logs.md).

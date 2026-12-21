# API Gateway (`APIgateway`) — Technical Documentation

This folder documents the behavior that is currently implemented in code for the `APIgateway` module.

---

## 1. Scope and Responsibilities

The gateway is a Spring Cloud Gateway (WebFlux) application and the single public entry point of the system. It has no business logic, database or REST controllers of its own.

Current implemented responsibilities:

* Terminate HTTPS with a local PKCS12 keystore: instance 1 on `7979` (PC1), instance 2 on `7980` (PC4). Clients do not call these ports directly: HAProxy on PC1 (`443`) hands each TLS connection to one of them (round robin, health checks, failover).
* Route requests by path prefix to the five business services, resolved through Eureka (`lb://<service-name>`).
* Validate the Keycloak JWT (signature, issuer, expiry) on every `/api/**` request (`GatewaySecurityConfig`, OAuth2 resource server) and forward it unchanged.
* Load-balance across registered instances of each service (Spring Cloud LoadBalancer, round robin).

Important implementation notes:

* A `test` profile for CI repeats the routes with Eureka on `localhost` (see `routing-and-security.md`, section 1).
* The gateway does not check the audience or the roles; every business service validates the token again and checks the role (see `../../docs/global-network-and-ports.md`, section 7).
* The gateway's end-to-end test (`support/GatewayHttpTest`) gets a token for `planner` from Keycloak (`support/KeycloakLogin`).
* Every rejection by the gateway is `401 Unauthorized` with an empty body and a `WWW-Authenticate: Bearer` header.
* There is no rate limiting, CORS configuration, retry or circuit breaker configured in the gateway.
* The H2 / Swagger paths of the services are not routed.

---

## 2. Runtime and Configuration

| Resource / Parameter | Current Value | Description |
| :--- | :--- | :--- |
| Application Name | `APIgateway` | Registered in Eureka as `APIGATEWAY` |
| Port | `7979` (HTTPS); `7980` for instance 2 | `server.port`, overridden by `SERVER_PORT` |
| TLS (SSL bundle `internal`) | `PKI_KEYSTORE_LOCATION` (default `file:/pki/keystore.p12`), `PKI_TRUSTSTORE_LOCATION` (default `file:/pki/truststore.p12`), `PKI_STORE_PASSWORD` | Gateway certificate signed by the group's private CA (`pki/generate-certs.sh`), used in every profile. Clients are not asked for a certificate (`server.ssl.client-auth=none` in `mtls`) |
| mTLS to the services (profile `mtls`) | `spring.cloud.gateway.server.webflux.httpclient.ssl.ssl-bundle=internal` | The gateway presents its certificate to the services and trusts only the private CA; registers in Eureka as secure |
| Token issuer | `aisafe.security.issuer-uri` ← `KEYCLOAK_ISSUER_URI` | Default `http://localhost:8180/realms/aisafe`; Docker: `http://${IP_PC1}:8180/realms/aisafe` |
| JWKS | `aisafe.security.jwk-set-uri` ← `KEYCLOAK_JWK_SET_URI` | Default `<issuer>/protocol/openid-connect/certs` |
| Service Registry | `${EUREKA_URL_1},${EUREKA_URL_2}` | Both discovery nodes |
| Actuator | `/actuator/health`, `/actuator/info`, `/actuator/prometheus` | Scraped by Prometheus over HTTPS |
| Tracing and logs (#60) | `OTLP_TRACING_ENDPOINT` (default `http://localhost:4318/v1/traces`), `OTLP_LOGGING_ENDPOINT` (default `http://localhost:3100/otlp/v1/logs`), `management.tracing.sampling.probability=1.0` | First span of every request (W3C `traceparent` forwarded to the services); spans to Jaeger and logs to Loki over OTLP HTTP. `AccessLogWebFilter` writes one line per request (method, path without query, status, ms), including `401`/`403`. `TelemetryMaskingConfig` masks JWTs, `Bearer`/`Basic` credentials, passwords and secrets before export (RGPD). `TraceVolumeLimitConfig` cuts attribute values (stack traces) at 4 096 characters and exports at most 100 spans per trace per instance, so a redelivery loop cannot fill Jaeger. Package `com.sidis.APIgateway.tracing`; see [`docs/observability-tracing-and-logs.md`](../../docs/observability-tracing-and-logs.md) |

Docker (`docker-compose.yml`): `api-gateway-1` (profile `pc1`, `7979:7979`, registers with `${IP_PC1}`) and `api-gateway-2` (profile `pc4`, `7980:7980`, registers with `${IP_PC4}`). Both run with `SPRING_PROFILES_ACTIVE=mtls`, mount `pki/out/api-gateway/keystore.p12` and `pki/out/truststore.p12` read-only, and trust the same Keycloak issuer, so a token works on either.

In front of them, `haproxy` (profile `pc1`, `haproxy.cfg`) listens on `443` in TCP mode and balances between `${IP_PC1}:7979` and `${IP_PC4}:7980`. TLS is not terminated by HAProxy, so clients see the gateway's certificate, signed by the private CA. Live stats: `http://192.168.137.1:8404/stats`. Details: [`../../docs/global-network-and-ports.md`](../../docs/global-network-and-ports.md), section 2.

---

## 3. Documentation Index

This `docs/` directory is organized as follows:

* `routing-and-security.md`: Route table, token validation rules and known limitations.
* `architecture/architecture-c4-level3.md`: Component-level architecture aligned with current classes.
* `architecture/architecture-c4-level3.puml`: PlantUML source of the architecture diagram.
* `sequence-diagrams/README.md`: Dynamic behavior of a request through the gateway.
* `sequence-diagrams/scenario-1-routed-request.puml`: Sequence for public and protected routes.

---

## 4. Quick Start

Start `discovery-service` first, then the gateway:

```bash
./mvnw spring-boot:run
```

Get a token from Keycloak and call a protected route:

```bash
curl -X POST http://<IP_PC1>:8180/realms/aisafe/protocol/openid-connect/token \
  -d grant_type=password -d client_id=aisafe-web -d username=admin -d "password=$AISAFE_ADMIN_PASSWORD"

curl -k -H "Authorization: Bearer <token>" https://192.168.137.1/api/hangar/analytics/status-summary
```

`-k` is needed unless the client trusts the private CA (`curl --cacert pki/out/ca/ca.crt ...`). Without HAProxy (one machine), use `https://localhost:7979` instead. The gateway needs `PKI_STORE_PASSWORD` and the files from `pki/generate-certs.sh` to start, also locally.

---

## 5. Tests

`APIgatewayApplicationTests` (via `support/GatewayHttpTest`) is an end-to-end test, not a Spring context test:

* It gets a token for `planner` from Keycloak and calls `GET /api/hangar/analytics/status-summary` through the real gateway, expecting `200`.
* It needs Keycloak, the gateway, `discovery-service` and `aircraft-service` already running, and `AISAFE_PLANNER_PASSWORD` set. Without them, `./mvnw verify` fails on this module.
* `SIDIS_BASE_URL`, `KEYCLOAK_TOKEN_URL` and `KEYCLOAK_CLIENT_ID` override the defaults.
* The CI workflow starts Keycloak, Eureka, the gateway and all services, waits 120 seconds, and only then runs `./mvnw verify`.

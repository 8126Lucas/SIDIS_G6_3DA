# API Gateway — Routing and Security (As Implemented)

---

## 1. Route Table

Routes are defined in `application.properties` (`spring.cloud.gateway.server.webflux.routes[*]`).

| Route Id | Path Predicate | Target |
| :--- | :--- | :--- |
| `aircraft-service` | `/api/hangar/**`, `/api/catalog/**`, `/api/v3/aircraft/**` | `lb://aircraft-service` |
| `airport-service` | `/api/airports/**` | `lb://airport-service` |
| `maintenance-service` | `/api/maintenance/**` | `lb://maintenance-service` |
| `route-service` | `/api/routes/**` | `lb://route-service` |
| `flight-service` | `/api/flights/**`, `/api/v3/flights/**` (SFO saga) | `lb://flight-service` |

* All five routes use the `spring.cloud.gateway.server.webflux.routes[n].*` keys.
* The `test` profile (`application-test.properties`, used by CI) declares the same five routes (including `/api/v3/flights/**`, needed by the SFO saga E2E test) and points Eureka to `http://localhost:8761/eureka/`.
* Paths are forwarded unchanged (no `StripPrefix` / `RewritePath`), and so is the `Authorization` header.
* With a valid token, a path under `/api/` that matches no route returns `404 Not Found`; without a token it returns `401` first.
* `lb://` names are resolved through the Eureka registry; if no instance is registered, the gateway returns `503 Service Unavailable`.
* With the `mtls` profile (Docker) the gateway talks to the services over **HTTPS with its own client certificate** (mTLS, private CA) and only accepts service certificates of that CA; the services refuse any caller without such a certificate. Without `mtls` (`test` profile, CI) it uses plain HTTP to the services. Details: [`docs/security-mtls-and-secrets.md`](../../docs/security-mtls-and-secrets.md).
* There is no `/api/auth/**` route any more: tokens come from Keycloak (`http://<IP_PC1>:8180`), which clients call directly.

---

## 2. Token Validation (`GatewaySecurityConfig`)

The gateway is an OAuth2 resource server (Spring Security WebFlux, `spring-boot-starter-oauth2-resource-server`).

| Path | Rule |
| :--- | :--- |
| `/actuator/health`, `/actuator/health/**`, `/actuator/info`, `/actuator/prometheus` | Public |
| `/api/**` | Valid Keycloak JWT required |
| Anything else | Denied |

A token is valid when (`ReactiveJwtDecoder` built from the realm JWKS):

| Check | Source |
| :--- | :--- |
| RS256 signature matches a key of the realm | `aisafe.security.jwk-set-uri` (default `${aisafe.security.issuer-uri}/protocol/openid-connect/certs`, cached) |
| `iss` equals the configured issuer | `aisafe.security.issuer-uri` ← `KEYCLOAK_ISSUER_URI` (default `http://localhost:8180/realms/aisafe`) |
| `exp` / `nbf` within 60 s of clock skew | Spring Security default |

Otherwise the gateway answers `401 Unauthorized` with an empty body and a `WWW-Authenticate: Bearer …` header. The gateway does **not** check the audience or the roles: each business service validates the token again with its own audience and checks the role of the endpoint (`403`), see [`../../docs/security-access-matrix.md`](../../docs/security-access-matrix.md).

No headers are added: the old `X-User-Name` and `X-Gateway-Secret` are gone, and the services no longer trust any header from the gateway.

Decision: [`ADR-005`](../../docs/architecture/decisions/ADR-005-keycloak-replaces-auth-service.md).

---

## 3. Known Limitations

* **Two validations per request.** The gateway and the service both check the token (defence in depth); the cost is low because both use the cached JWKS.
* **No error body.** `401` responses have no JSON payload, unlike the `ErrorDetails` returned by the services.
* **Client certificate not required from clients.** The public side keeps `client-auth=none`, so the gateway authenticates clients only by their token.

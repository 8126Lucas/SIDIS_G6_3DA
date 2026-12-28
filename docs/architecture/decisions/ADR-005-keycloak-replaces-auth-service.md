# ADR: Keycloak replaces auth-service

**Date:** December 4, 2026

**Status:** Accepted

**Author:** Martim Ferreira (1230850)

**Domain:** all services, `APIgateway` (WP4 - Authentication and Authorisation, issue #58)

## 1. Context
Until Sprint 2, `auth-service` issued HS256 JWTs signed with a secret (`security.jwt.secret`) copied into the gateway and every service. Only the gateway validated the token; the services trusted a fixed header (`X-Gateway-Secret: sidis-g6-secret`). Anyone who knew that string could call a service port directly and skip authentication, and in airport, flight and route the `@PreAuthorize` rules were not even active. Sprint 3 asks for a standard OAuth2 authorization server and for every service to validate tokens itself.

## 2. Decision
We use **Keycloak 26** (`quay.io/keycloak/keycloak:26.0.7`) as the authorization server, with the realm `aisafe` versioned in `keycloak/realm-aisafe.json`:

- **Realm roles:** `ADMIN`, `FLIGHT_PLANNER`, `MAINTENANCE_ENGINEER`, `AUDITOR` (read-only, every `GET`, including event history) and `SERVICE` (service accounts only). Old roles map as `BACKOFFICE → ADMIN`, `ATCC → FLIGHT_PLANNER`, `MAINTENANCE_TECHNICIAN`/`MAINTENANCE_SUPERVISOR → MAINTENANCE_ENGINEER`. The access matrix is in [`docs/security-access-matrix.md`](../../security-access-matrix.md).
- **Seed users:** `admin`, `planner`, `engineer`, `auditor`, one per role.
- **Clients:** `aisafe-web` (public, password grant and authorization code + PKCE, used by Postman, Newman and the E2E tests) and one **confidential client per service** (`aircraft-service`, `airport-service`, `flight-service`, `maintenance-service`, `route-service`) with a service account for Client Credentials.
- **Tokens:** RS256, `accessTokenLifespan` = 300 s. Audience mappers add the service client ids to `aud`: user tokens carry all five services; each service token carries only the services that client calls.
- **No secrets in the repository:** client secrets and seed passwords are `${ENV}` placeholders that Keycloak resolves when it imports the realm (`.env.example` lists them).
- **Every service is a resource server** (`spring-boot-starter-oauth2-resource-server`). `JwtDecoderConfig` validates the signature against the realm JWKS, `exp`/`nbf`, `iss` and that `aud` contains the service's own client id. `KeycloakJwtConverter` maps `realm_access.roles` to `ROLE_*` and uses `preferred_username` as the principal. `@PreAuthorize` authorises each endpoint. A denied rule answers `403`, never `500`.
- **The gateway** also validates signature, issuer and expiry (first barrier) and forwards the `Authorization` header unchanged. `X-Gateway-Secret` and `X-User-Name` are gone, and so is the `/api/auth/**` route.
- **Deployment:** Keycloak runs on PC1, port `8180`, in `start-dev --import-realm` mode with `KC_HOSTNAME=http://${IP_PC1}:8180`, so `iss` is the same no matter which PC asks for the token. Each service gets `KEYCLOAK_ISSUER_URI` and its `<SERVICE>_SERVICE_CLIENT_SECRET`.
- `auth-service` leaves the Maven build, docker-compose, the gateway, CI and CD. Its folder was kept at first and removed from the repository on 2026-12-16.

## 3. Consequences
### Positive:
- **No shared secret:** services only need Keycloak's public keys; calling a service port directly without a valid token answers `401`.
- **Defence in depth:** the token is checked at the gateway and again in each service, with per-service audience, so a token for one service is rejected by the others.
- **Standard protocol:** Postman, Newman and future clients (and the Kubernetes migration in #52) use the standard OIDC endpoints.

### Negative:
- **One more component:** Keycloak is a new single point of failure for logins. Services cache the JWKS, so tokens already issued keep working while Keycloak is down, but new tokens cannot be issued.
- **Dev mode:** `start-dev` uses an embedded H2 store and HTTP. Every restart re-imports the realm from the file (good for reproducibility, but changes made in the admin console are lost). Production use needs `start` with PostgreSQL and TLS (to be done with WP4 ticket #59, mTLS/TLS).
- **Password grant:** `aisafe-web` keeps the Resource Owner Password grant only for Postman/Newman/E2E automation; it is deprecated in OAuth 2.1 and must not be used by a real front end (use authorization code + PKCE, also enabled).

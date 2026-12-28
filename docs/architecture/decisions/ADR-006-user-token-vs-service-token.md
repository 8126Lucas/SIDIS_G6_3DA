# ADR: User token vs service token per interaction

**Date:** December 4, 2026

**Status:** Accepted

**Author:** Martim Ferreira (1230850)

**Domain:** all services (WP4 - Authentication and Authorisation, issue #58)

## 1. Context
With Keycloak (ADR-005), every call needs a JWT. Before, the services relayed the caller's token (`JwtTokenInterceptor`) together with the fixed `X-Gateway-Secret`. Relaying the user token breaks in two cases: the user's role is not enough for the downstream step (a `FLIGHT_PLANNER` scheduling a flight still needs the flight service to read data it cannot read itself), and there is no user at all (Saga consumers, scheduled jobs). We need one rule for which token each interaction carries.

## 2. Decision
- **User → service (through the gateway):** the user's token, from the `aisafe-web` client.
- **Service → other service (synchronous REST, and gRPC once #48 lands):** a **service token** obtained by the calling service with **Client Credentials** on its own confidential client. `ServiceTokenProvider` gets it, caches it until it expires and renews it. `ServiceTokenInterceptor` adds it to every call made with the load-balanced `RestClient.Builder`. The service account only has the `SERVICE` role, and only the endpoints other services call accept it.
- **Service → another instance of the same service (`PeerForwarder`):** the **user's token**. It is the same request, retried on a peer, so the peer must apply the user's own permissions. The interceptor never overwrites an `Authorization` header that is already there.
- **Asynchronous messages (RabbitMQ, Saga):** no token. The user who started the operation travels in the `x-principal` header (`PrincipalPropagation`, added automatically by the `RabbitTemplate` in flight-service and aircraft-service) so consumers and the event store can record the author of each event. In the SFO saga the principal also travels in the message body (`SagaMessage.principal`): the flight-service `SagaCommandPublisher` sets the header on every command, the participants (aircraft, airport, route) copy it to their replies, and `SfoSagaInstance.principal` records who started the saga.

| Interaction | Token | Audience | Endpoints that accept it |
| :--- | :--- | :--- | :--- |
| Client → gateway → any service | user (`aisafe-web`) | all five services | according to the user's role |
| flight → airport (`GET /api/airports/{iata}`) | service (`flight-service`) | `airport-service` | `SERVICE` |
| flight → route (`GET /api/routes`, `/{id}`, `/from/{iata}`, `PATCH /{id}`) | service (`flight-service`) | `route-service` | `SERVICE` |
| flight → aircraft (`GET /api/catalog/{model}`, `/api/hangar/aircraft[/{reg}]`, `/analytics/status-summary`) | service (`flight-service`) | `aircraft-service` | `SERVICE` (catalog: any authenticated) |
| aircraft → flight (`GET /api/flights`, `/aircraft/{reg}`) | service (`aircraft-service`) | `flight-service` | `SERVICE` (list: any authenticated) |
| aircraft → route (`GET /api/routes[/{id}]`) | service (`aircraft-service`) | `route-service` | `SERVICE` |
| airport → route (`GET /api/routes`, `/from/{iata}`) | service (`airport-service`) | `route-service` | `SERVICE` |
| route → airport (`GET /api/airports/{iata}`) | service (`route-service`) | `airport-service` | `SERVICE` |
| maintenance → aircraft (`GET /api/hangar/aircraft[/{reg}]`) | service (`maintenance-service`) | `aircraft-service` | `SERVICE` |
| any service → peer instance (`PeerForwarder`) | user (relayed) | same service | according to the user's role |
| Saga / RabbitMQ messages | none; `x-principal` header | — | — |

**gRPC hook (#48):** the client interceptor puts `authorization: Bearer <serviceTokenProvider.token()>` in the call metadata; the server reuses the service's `JwtDecoder` bean to validate it and checks the `SERVICE` role.

## 3. Consequences
### Positive:
- **Least privilege:** a service account can only call the read endpoints (and the route `PATCH`) that another service really uses, and only on the services listed in its audience mappers. It cannot create models, routes or flights.
- **Works without a user:** Saga steps and background jobs can call other services.
- **Few token requests:** one Client Credentials request per service every ~5 minutes, not one per call.

### Negative:
- **The downstream service no longer sees the end user** on synchronous calls; it only sees `service-account-<client>`. Where the user matters (event authorship), it must travel explicitly (`x-principal`).
- **A new internal call needs two changes:** the audience mapper in `realm-aisafe.json` and `SERVICE` in the target endpoint's `@PreAuthorize`. Without them the call fails with `401` (audience) or `403` (role).

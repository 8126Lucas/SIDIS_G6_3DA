# ADR: gRPC with Protobuf and JWT Metadata for Synchronous Internal Service Communication

**Date:** December 7, 2026

**Status:** Accepted (implemented in #48). Ports and mTLS updated on December 27, 2026.

**Author:** Lucas Santos (1241008)

**Domain:** aircraft-service, route-service, maintenance-service (issue #48)

## Context
Internal synchronous queries between microservices (`aircraft-service` querying `route-service`, and `maintenance-service` querying `aircraft-service`) were implemented over HTTP/REST with JSON payloads. While functional, JSON over HTTP/1.1 introduces higher serialization overhead, lacks strict compile-time schema enforcement across service boundaries, and couples application services directly to REST client implementations.

To improve inter-service contract rigor, performance, and type safety without disrupting ongoing asynchronous Saga work in `flight-service`, we need to introduce gRPC with Protocol Buffers for these synchronous service-to-service interactions while preserving the existing Keycloak OAuth2/OIDC security model and Eureka service discovery.

## Decision
1. **Scope and Contracts (`.proto`):**
    - `route-service` exposes `RouteGrpcService` (`GetAllRoutes`, `GetRouteById`) defined in `route.proto`.
    - `aircraft-service` exposes `AircraftGrpcService` (`GetAircraftByRegistration`) defined in `aircraft.proto`.
    - `maintenance-service` acts purely as a gRPC client consuming `AircraftGrpcService`.
    - `flight-service` interactions were intentionally excluded from this change to avoid merge conflicts with concurrent Saga orchestration work. Its synchronous reads still use REST.

2. **Port Allocation (`+2000` offset) and Lifecycle:**
    - Standalone Netty gRPC servers run on HTTP port `+2000`: `10081` for `aircraft-service` (HTTP `8081`) and `10131` for `route-service` (HTTP `8131`). `GRPC_SERVER_PORT` changes the port. Management and Prometheus endpoints have no port of their own: they use the HTTP port.
    - `GrpcServerLifecycle` implements Spring `SmartLifecycle` to bind and gracefully shut down the Netty server alongside the Spring application context.

3. **Service Discovery via Eureka Metadata:**
    - gRPC servers publish `eureka.instance.metadata-map.grpc.port=${grpc.server.port}` to Eureka.
    - `EurekaGrpcChannelManager` resolves healthy instances via `DiscoveryClient`, reads `grpc.port` from instance metadata, selects instances in round-robin, caches `ManagedChannel` connections by `host:port`, and closes them on `@PreDestroy`.

4. **Security over gRPC Metadata (JWT RS256 + `ROLE_SERVICE`):**
    - **Transport:** with the `mtls` profile (#59, [ADR-009](ADR-009-mtls-in-application-vs-service-mesh.md)) the servers require a client certificate (`ClientAuth.REQUIRE`). The JWT is still checked on every call.
    - **Client side:** `BearerTokenClientInterceptor` attaches `authorization: Bearer <token>` to outgoing RPC metadata using `ServiceTokenProvider` (Keycloak Client Credentials grant).
    - **Server side:** `JwtGrpcServerInterceptor` extracts the Bearer token from incoming metadata, validates signature (JWKS), issuer, audience, and expiration locally via `JwtDecoder`, maps realm roles via `KeycloakJwtConverter`, and enforces `ROLE_SERVICE` (returning `UNAUTHENTICATED` when missing/invalid and `PERMISSION_DENIED` when lacking the service role).

5. **GoF Adapter Pattern and Resilience:**
    - **Server outbound adapters** (`AircraftGrpcOutboundAdapter`, `RouteGrpcOutboundAdapter`) isolate CQRS read models (`AircraftRedis`, `RouteReadModel`) from generated Protobuf classes.
    - **Client inbound adapters** (`RouteGrpcAdapter`, `AircraftGrpcAdapter`) implement the domain-facing client interfaces (`RouteClient`, `AircraftClient`) annotated with `@Primary`, translating Protobuf messages into internal DTOs (`RouteClientDTO`, `AircraftClientDTO`) and mapping canonical gRPC status codes (`NOT_FOUND`).
    - Outgoing RPCs have a [900 ms deadline per attempt](ADR-016-timeout-bulkhead-fallback.md) and use [Resilience4j Retry](ADR-015-retry-backoff-jitter.md) for transient failures. The auxiliary methods `getRoutesByAircraft` and `findAll` have no RPC in the contract and delegate directly to the REST clients.

## Alternatives considered
- **Third-party `grpc-spring-boot-starter` (yidongnan / LogNet):** rejected due to version compatibility friction with Spring Boot 3.4+ and Spring Security 6; managing `NettyServerBuilder` via `SmartLifecycle` keeps dependencies minimal (`io.grpc` + `protobuf-maven-plugin`) and gives explicit control over interceptors and shutdown.
- **mTLS instead of the JWT:** not chosen in #48; reusing the existing Keycloak RS256 `JwtDecoder` and `ServiceTokenProvider` keeps authentication uniform across REST, gRPC, and broker flows without extra certificate lifecycle infrastructure. mTLS was added later, in #59, together with the JWT and not in its place ([ADR-009](ADR-009-mtls-in-application-vs-service-mesh.md)).
- **Replacing all REST client methods at once:** rejected; keeping `RouteClient` and `AircraftClient` interfaces with REST fallback for non-contract methods avoids scope creep while allowing transparent migration via `@Primary`.

## Consequences
- Internal calls between `aircraft-service`, `route-service`, and `maintenance-service` now enforce strongly typed Protobuf contracts at compile time and authenticate via JWT metadata, over mTLS when the `mtls` profile is active.
- Docker Compose and local deployments must expose/allow internal traffic on the `+2000` gRPC ports (`10081`, `10131`) alongside the HTTP ports.
- Any future service migrating to gRPC only needs to define a `.proto` contract, register `grpc.port` in Eureka metadata, and provide a `@Primary` GoF Adapter implementing its client interface.
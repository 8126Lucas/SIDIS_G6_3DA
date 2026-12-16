# API Gateway (`APIgateway`) — C4 Level 3 Component View (As Implemented)

This document describes the current internal component architecture at C4 Level 3 based on implemented classes and configuration.

---

## 1. Current Component Responsibilities

The gateway has two classes; the rest of its behavior comes from Spring Cloud and Spring Security configuration.

* **`APIgatewayApplication`**
   * Spring Boot entry point with `@EnableDiscoveryClient`.
* **Route definitions** (`application.properties`)
   * Five routes mapping path prefixes to `lb://` service names (see `routing-and-security.md`).
* **`GatewaySecurityConfig`**
   * `SecurityWebFilterChain`: actuator health/info/prometheus public, `/api/**` needs a valid JWT, everything else denied.
   * `ReactiveJwtDecoder`: validates the RS256 signature with Keycloak's JWKS, the issuer and the expiry.
* **Spring Cloud LoadBalancer**
   * Resolves `lb://` URIs to instances fetched from Eureka (round robin).
* **Eureka Client**
   * Registers the gateway and fetches the registry from `discovery-service`.
* **Netty HTTPS server**
   * TLS termination with the gateway certificate of the private CA (SSL bundle `internal`, files from `pki/generate-certs.sh`); with the `mtls` profile the same bundle is the client certificate towards the services.

External dependencies:

* `discovery-service` (Eureka nodes `8761` / `8762`).
* Keycloak (PC1, `8180`): JWKS of realm `aisafe`.
* The five business services, called over HTTP.

---

## 2. Architecture Diagram Source

PlantUML source file:

* `architecture-c4-level3.puml`

---

## 3. Data Flow and Dependencies

1. The client gets a token from Keycloak, then sends an HTTPS request to HAProxy (`https://192.168.137.1`, port `443`), which passes the TLS connection to one of the two gateway instances (`7979` on PC1 or `7980` on PC4).
2. The security filter chain validates the Bearer token (signature, issuer, expiry); on failure it ends the exchange with `401`.
3. The route predicates select a route by path prefix.
4. The LoadBalancer picks an instance of the target service from the Eureka registry.
5. The request is forwarded over HTTP with the same `Authorization` header, and the service response is returned to the client unchanged. The service validates the token again (audience, roles).

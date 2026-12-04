# API Gateway — Sequence Diagrams and Dynamic Views (As Implemented)

This document describes runtime behavior aligned with the current code implementation.

---

## 1. Scenario 1: Routed Request

### Description

Scenario 1 shows how a client gets a token from Keycloak and how the gateway handles a protected route (`GET /api/hangar/analytics/status-summary`), including token validation and load balancing.

### Sequence Diagram Source

* `scenario-1-routed-request.puml`

### Key Steps

1. The client gets an access token from Keycloak (realm `aisafe`, client `aisafe-web`).
2. The client calls HAProxy over HTTPS (`https://192.168.137.1`); HAProxy passes the connection to one of the two gateways (`7979` or `7980`).
3. `GatewaySecurityConfig` validates the token: a missing header, a non-Bearer header, a bad signature, a wrong issuer or an expired token returns `401` with an empty body.
4. The route is selected by path prefix and the LoadBalancer picks an instance of the target service from the Eureka registry; with no instance registered the gateway returns `503`.
5. The request is forwarded over HTTP with the same `Authorization` header. The service validates the token again (including its audience) and checks the role (`403` if it does not match).
6. The service response goes back to the client unchanged.

---

## 2. Exception Summary

| Case | Where | HTTP Status |
| :--- | :--- | :--- |
| Missing / non-Bearer / invalid / expired token, wrong issuer | API Gateway | `401 Unauthorized` |
| Valid token, path under `/api/` matches no route | API Gateway | `404 Not Found` |
| No instance of the target service registered | API Gateway | `503 Service Unavailable` |
| Token without the service in `aud` | Downstream service | `401 Unauthorized` |
| Valid token, role not allowed on the endpoint | Downstream service | `403 Forbidden` |
| Business errors | Downstream service | As returned by the service |

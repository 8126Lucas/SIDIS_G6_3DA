# Flight Operations API: v3 and deprecation of v2

## Versions

| Version | Base path | Collection response | Status |
|---|---|---|---|
| v2 | `/api/flights` | JSON array | Deprecated on 2027-01-01, removed on 2027-07-01 |
| v3 | `/api/v3/flights` | `{"items": [...], "nextCursor": "..."}` | Current |

## v3 collection

`GET /api/v3/flights?limit=20&cursor=<opaque>`

* `limit`: 1 to 100, default 20. Invalid `limit` or `cursor` returns `400`.
* Items are ordered by `flightId`. `nextCursor` is `null` on the last page.
* The cursor is opaque: clients pass it back unchanged.

## Migration

| v2 | v3 |
|---|---|
| `GET /api/flights` | `GET /api/v3/flights` (read `items`, follow `nextCursor`) |
| `POST /api/flights/scheduled` (`201`) | `POST /api/v3/flights` (`202`, then poll `/api/v3/flights/sagas/{sagaId}`) |
| `GET /api/flights/aircraft/{registrationNumber}` | `GET /api/v3/flights/aircraft/{registrationNumber}` (unchanged body) |
| `GET /api/flights/reports/route-utilization` | `GET /api/v3/flights/reports/route-utilization` (unchanged body) |

## HTTP headers on every v2 response

```
Deprecation: @1798761600
Sunset: Thu, 01 Jul 2027 00:00:00 GMT
Link: </api/v3/flights>; rel="successor-version"
```

`Deprecation` follows RFC 9745 and `Sunset` follows RFC 8594. Dates are set by
`sidis.api.v2.deprecation` and `sidis.api.v2.sunset`.

## Plan

| Date | Action |
|---|---|
| Release of v3 | v2 and v3 available, v2 marked `deprecated` in OpenAPI, headers sent |
| 2027-01-01 | v2 officially deprecated: no new features, only critical fixes |
| Until 2027-04-01 | Migrate known consumers: `aircraft-service` (`FlightRestClientService`), Postman collections, E2E tests |
| 2027-06-01 | Check remaining v2 traffic and warn its owners |
| 2027-07-01 | Sunset: remove v2 if there is no traffic for 14 days; v2 paths then return `404` or `410` |

## Monitoring v2 usage

```promql
sum by (uri, method) (increase(http_server_requests_seconds_count{uri=~"/api/flights.*"}[7d]))
```

## Rollout note

v3 is additive, so v2 clients are not affected. During a canary, a `GET /api/v3/flights`
routed to a pod with the old version fails: move clients to v3 only after promotion.

## How to test

Unit tests:

```bash
./mvnw -pl flight-service test -Dtest='FlightApiVersioningTest,FlightControllerTest' -Dsurefire.failIfNoSpecifiedTests=false
```

Against the k3d cluster, from the repository root:

```bash
pkill -f "kubectl.*port-forward"; sleep 2
kubectl -n sidis port-forward svc/keycloak 8180:8180 >/dev/null 2>&1 &
kubectl -n sidis port-forward svc/api-gateway 7979:7979 >/dev/null 2>&1 &
sleep 5
set -a; source .env; set +a
TOKEN=$(curl -s -X POST http://localhost:8180/realms/aisafe/protocol/openid-connect/token \
  -d grant_type=password -d client_id=aisafe-web -d username=planner \
  -d "password=$AISAFE_PLANNER_PASSWORD" | python3 -c 'import sys,json;print(json.load(sys.stdin)["access_token"])')

# v2: array, with Deprecation, Sunset and Link headers
curl -ki -H "Authorization: Bearer $TOKEN" https://localhost:7979/api/flights
# v3: {"items": [...], "nextCursor": "..."}, without those headers
curl -ki -H "Authorization: Bearer $TOKEN" "https://localhost:7979/api/v3/flights?limit=2"
# v3, next page: use the nextCursor value from the previous answer
curl -ki -H "Authorization: Bearer $TOKEN" "https://localhost:7979/api/v3/flights?limit=2&cursor=Mg"
# v3, invalid limit: 400
curl -ki -H "Authorization: Bearer $TOKEN" "https://localhost:7979/api/v3/flights?limit=0"
```

A `401` produced by the gateway does not reach flight-service, so it carries no deprecation headers.

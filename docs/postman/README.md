# Postman collection

Integration tests for the whole AISafe system, sent through the API Gateway.

| File | Purpose |
| --- | --- |
| `AISafe-Global-System.postman_collection.json` | The collection |
| `AISafe-Lab.postman_environment.json` | URLs of the system spread over the 5 PCs (entry through HAProxy) |
| `AISafe-Local.postman_environment.json` | URLs of a system running on one machine (gateway on `7979`) |
| `SIDIS HTTP Tests.postman_collection.json` | Older collection, kept up to date by the team and run by CI (see below) |

Tokens come from **Keycloak** (realm `aisafe`, public client `aisafe-web`, password grant), not from the API. Both collections read the token endpoint from `keycloakTokenUrl` and the seed user passwords from `adminPassword`, `plannerPassword`, `engineerPassword` and `auditorPassword`. The passwords are not stored in the files: set them in the environment (they are `secret` variables, empty in the repository) or pass them to Newman with `--env-var`. They are the values of `AISAFE_<USER>_PASSWORD` in `.env`.

## Collection run by CI

The `postman-tests` job in `ci.yml` runs `SIDIS HTTP Tests.postman_collection.json` (not the global one) with `newman run ... --insecure --env-var adminPassword=… --env-var plannerPassword=… --env-var engineerPassword=… --env-var auditorPassword=…`. It has 76 requests (aircraft, maintenance, airports, routes, flights, security and validation), calls `https://localhost:7979` and `http://localhost:8180` directly (no environment file), and gets one Keycloak token per role at the start (`Setup - Keycloak token - admin/engineer/planner/auditor`), saving `adminToken`, `engineerToken`, `plannerToken` and `auditorToken` so each request uses the role it needs. The folder `WP4 - Keycloak roles (401 / 403 / 200)` checks the token endpoint errors and the role matrix (for example `engineer` creating a model → `403`, `auditor` reading a report → `200`, `auditor` creating a route → `403`).

## Environments

| Variable | `AISafe - Lab (5 PCs)` | `AISafe - Local` |
| --- | --- | --- |
| `baseUrl` | `https://192.168.137.1` (HAProxy on PC1, port `443`) | `https://localhost:7979` |
| `discoveryUrl` | `http://192.168.137.1:8761` | `http://localhost:8761` |
| `aircraftDirectUrl` | `http://IP_PC2:8081`: replace `IP_PC2` with PC2's address | `http://localhost:8081` |
| `keycloakTokenUrl` | `http://IP_PC1:8180/realms/aisafe/protocol/openid-connect/token`: replace `IP_PC1` | `http://localhost:8180/realms/aisafe/protocol/openid-connect/token` |
| `adminPassword`, `plannerPassword`, `engineerPassword`, `auditorPassword` | empty, fill in (secret) | empty, fill in (secret) |

In the lab every request goes to HAProxy, without a port. HAProxy hands each connection to one of the two gateways (`7979` on PC1, `7980` on PC4), so the collection does not need to know which gateway answers. Live traffic per gateway: `http://192.168.137.1:8404/stats`.

`aircraftDirectUrl` is only used by the test that calls a service without the gateway and without a token, to check the `401` (the service validates tokens itself).

## Running it

Start the system first and wait until the services are registered in Eureka.

**Postman app**

1. Import the collection and the environment, select `AISafe - Lab (5 PCs)` or `AISafe - Local`, and fill in the four password variables.
2. Turn off *Settings > General > SSL certificate verification*. HAProxy passes TLS through, so the client still sees the gateway's self-signed certificate.
3. Open any request and send it, or use *Run collection* on the collection or on a folder.

**Command line**

```sh
npx newman run docs/postman/AISafe-Global-System.postman_collection.json \
  -e docs/postman/AISafe-Lab.postman_environment.json -k \
  --env-var adminPassword=$AISAFE_ADMIN_PASSWORD --env-var plannerPassword=$AISAFE_PLANNER_PASSWORD \
  --env-var engineerPassword=$AISAFE_ENGINEER_PASSWORD --env-var auditorPassword=$AISAFE_AUDITOR_PASSWORD
```

Use `AISafe-Local.postman_environment.json` instead when the system runs on one machine.

`-k` accepts the self-signed certificate. Add `--folder "06 - Flight Service"` to run one folder.

## Organisation

| Folder | Content |
| --- | --- |
| `00 - Setup` | Gets an `admin` token from Keycloak and resets the generated data. Use it to repeat a run in the Postman app |
| `01 - Keycloak` | One token per seed user (`admin`, `planner`, `engineer`, `auditor`), token errors (`401`) |
| `02 - Gateway and Discovery` | Requests without or with an invalid token, direct access to a service without a token (`401`), unknown route, Eureka registry |
| `WP4 - Keycloak roles (401 / 403 / 200)` | Role matrix checks: forbidden roles (`403`), read-only `auditor`, allowed roles (`200`) |
| `03 - Aircraft Service` | Catalog, Hangar, Analytics |
| `04 - Airport Service` | Registration, Lookup, Updates, Analytics |
| `05 - Route Service` | Create, Lookup, Update, Analytics and export |
| `06 - Flight Service` | Schedule, Lookup and reports |
| `07 - Maintenance Service` | Templates, Records, Reports, Parts, Complete record |
| `08 - End-to-End Journeys` | New aircraft to scheduled flight; maintenance lifecycle; scheduling Sagas (see below) |
| `09 - Known Issues` | Bugs found in the API, pinned at their current behaviour |

Request names follow `Action - expected status [user story]`, for example `Create model - 201 [US101]`.

### Scheduling Sagas (Journey 3)

`Journey 3 - Scheduling Sagas: one completed, one rejected by the curfew` is the only folder that starts SFO Sagas (`POST /api/v3/flights`; the other requests use the older `POST /api/flights/scheduled`). It creates its own aircraft, uses the seeded route LIS-MAD, waits for each Saga to end and checks the result. It can run on its own and be repeated:

```sh
npx newman run docs/postman/AISafe-Global-System.postman_collection.json \
  -e docs/postman/AISafe-Local.postman_environment.json -k \
  --folder "Journey 3 - Scheduling Sagas: one completed, one rejected by the curfew" \
  --env-var adminPassword=$AISAFE_ADMIN_PASSWORD
```

Each run adds, in Prometheus: 2 to `saga_started_total`, 1 to `saga_completed_total` and 1 to `saga_compensated_total{reason="CURFEW"}`. With so few Sagas the alert `SidisSagaCompensationRateAbove5Percent` fires for about 5 minutes ([runbook](../observability-metrics-and-alerts.md#sidissagacompensationrateabove5percent)).

## Authentication and data

* Requests inherit `Bearer {{token}}` from the collection. A collection-level script gets a Keycloak token for `authUsername` (`admin`) with `adminPassword` when the token is missing or about to expire (tokens last 5 minutes; the script renews after 4), so any request can be sent on its own.
* The same script generates unique values for each run (`modelName`, `aircraftReg`, `airportIata`, ...). In the app these values persist between runs, so run `00 - Setup` before repeating the collection. Newman starts fresh every time.
* Each folder runs on its own, but the requests inside a service folder depend on each other. Run them in order.
* Some tests check the seeded data, such as the costs of CS-TUA. If they fail after manual changes, restart the services to reset their in-memory databases.
* Every service enforces its roles (see [`../security-access-matrix.md`](../security-access-matrix.md)). `admin` passes every rule; the role tokens saved by `01 - Keycloak` (`plannerToken`, `engineerToken`, `auditorToken`) are used by the `WP4` folder to check the `403` cases.

## Expected statuses

The tests describe the API as implemented. In particular, `DomainException` answers `409` in most services (an unknown airport or route, invalid credentials) and `404` in maintenance-service.

## Known issues

Each test in `09 - Known Issues` pins a wrong behaviour, so a run stays green and the bug stays visible. If one of those requests starts failing, the bug was probably fixed: update the expectation and move the request to its service folder.

| Issue | Current | Should be |
| --- | --- | --- |
| `GET /api/hangar/analytics/fuel-efficiency` when flights exist | `500` | `200` |
| Reactivating a suspended route | `409` | `200` |
| `GET /api/routes/alternatives` without a required parameter | `500` | `400` |

All three were reproduced by hand against commit `5240749`. Three requests of the folder no longer describe a bug and should be moved to their service folders with the new expectation: `Compatible routes of D-ABXA` (the endpoint returns routes; it still fails because the test expects an empty list), `Filter records by attribute only - 500` (now `200`) and the duplicate model request (now `409` instead of `201`).

## Status on 2026-12-27 (Sagas, issue #61)

Run on the k3d cluster, `SIDIS HTTP Tests` first.

* **`SIDIS HTTP Tests` (CI):** 76 requests, 57 assertions, 1 failure: US103 got the new aircraft as `INACTIVE` instead of `AVAILABLE`. Creating and reading 12 other aircraft in the same way did not repeat it. US106, US207 (`POST /api/airports/`, with a final slash) and US212 (`GET /api/flights/scheduled`, which only accepts `POST`) answer `500`, but they have no assertions, so the run does not show it.
* **`AISafe-Global-System`:** 342 assertions, 49 failures, none in Journey 3. Two are the direct call to `aircraft-service` (`aircraftDirectUrl`), which was not reachable from outside the cluster. The others are in the groups of the table below; most come from `OPO` in `UNDER_MAINTENANCE`.

## Status on 2026-12-04 (Keycloak, issue #58)

Run locally with the `test` profile plus Keycloak (see [`../ci-cd-pipelines.md`](../ci-cd-pipelines.md), section 1.5).

**`SIDIS HTTP Tests` (CI):** 76 requests, 57 assertions, 0 failures on a fresh database (11 of them are the `WP4 - Keycloak roles` checks). It is still not repeatable on the same database: after the Java E2E tests or a previous run, the 3 report checks that expect only the seeded maintenance data (US220 costs, US221 turnaround) fail, and it leaves `OPO` in `UNDER_MAINTENANCE` (US109).

**`AISafe-Global-System`:** 48 of 330 assertions fail, the same 48 in two runs in a row (run after `SIDIS HTTP Tests`). None of them is a `401`/`403`: every authentication and role check of the collection passes. The remaining causes are the same as before the Keycloak change:

| Cause | Failed assertions |
| --- | --- |
| `OPO` left in `UNDER_MAINTENANCE` by `SIDIS HTTP Tests`, so the routes and flights from `OPO` are refused (`Airport is not operational`), and the requests that depend on them fail with them (`500`/`400` on the missing route id) | 32 |
| Expectation out of date: templates and records now answer `201` (was `200`) | 5 |
| Known issues that are no longer bugs (duplicate model now `409`, compatible routes not empty, records by attribute only now `200`) | 4 |
| Expectation out of date: unknown airport `404` (was `409`), unknown model `409` (was `404`) | 2 |
| Aircraft features search returns an empty list for the seeded features | 1 |
| Reactivating a suspended route (known issue): its route could not be created first, for the same `OPO` reason | 4 |

The 23 role failures and the 3 empty alerts of the previous status are gone: the default user is now `admin` (all endpoints) and `maintenance-service` calls `aircraft-service` with its own service token.

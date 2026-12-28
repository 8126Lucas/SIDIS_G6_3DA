# AISafe Flight Management System — CI/CD Pipelines

The repository has two GitHub Actions workflows in `.github/workflows/`: **CI** (`ci.yml`) checks that the whole system builds and passes its tests, and **CD** (`cd.yml`) turns a successful CI run into Docker images published on the project's GitHub page (GitHub Container Registry).

---

## 1. CI — `SIDIS Monorepo CI` (`ci.yml`)

### 1.1. Triggers

* `push` to `main` (this run is what triggers CD).
* `pull_request` targeting `main`.
* A pull request with the label `documentation` skips `compile`, and therefore every job that depends on it. `secret-scan` still runs.

### 1.2. Jobs

The `helm-lint` job runs `helm lint` and `helm template` on `deploy/helm/sidis`, and `promtool check rules` and `promtool test rules` (image `prom/prometheus:v2.53.0`) on the alert rules and the SLO rules. The other five jobs are listed below; all run on `ubuntu-latest`; the Java ones use JDK 21 (Temurin, Maven cache).

| Job | What it does |
| :--- | :--- |
| `secret-scan` — Secret Scanning (gitleaks) | Independent of the others. Checks out the **whole history** (`fetch-depth: 0`), downloads gitleaks 8.30.1 and runs `gitleaks git . --config .gitleaks.toml --gitleaks-ignore-path .gitleaksignore --redact --verbose --no-banner`. Fails if any commit adds a secret (see 1.6). |
| `compile` — Compilação Preliminar | `./mvnw clean package -DskipTests`. If any module does not compile, the workflow stops here (fail-fast) and the slower jobs never start. |
| `java-tests` — Build e Testes Java E2E | Needs `compile`. Runs the system on the runner and then `./mvnw verify` (see 1.3). Prints the last 100 lines of every service log if a step fails. |
| `mtls-tests` — Testes mTLS (REST, gRPC e AMQPS) | Needs `compile`, runs in parallel with the other test jobs. Generates a throwaway CA (`bash pki/generate-certs.sh`), starts a RabbitMQ that only accepts TLS (`rabbitmq/20-tls.conf` and the generated certificates mounted, ports `5671` and `5672`), waits for `Server startup complete` and runs `./mvnw -B test -pl aircraft-service,airport-service,flight-service,maintenance-service,route-service -Dtest='Mtls*Test' -Dsurefire.failIfNoSpecifiedTests=false`. Prints the broker log on failure (see 1.7). |
| `postman-tests` — Testes de Integração Postman | Needs `compile`, runs in parallel with `java-tests`. Same service containers and databases; builds the jars and starts them with `java -Xmx256m -Dspring.profiles.active=test -jar ...` (discovery with `test,node1`), waits 120 s, installs Newman and runs `newman run "./docs/postman/SIDIS HTTP Tests.postman_collection.json" --insecure` with the seed user passwords passed as `--env-var` (`adminPassword`, `plannerPassword`, `engineerPassword`, `auditorPassword`). The global collection (`AISafe-Global-System`) is not run in CI. |

Both test jobs start the same service containers:

| Container | Host port | Used by |
| :--- | :--- | :--- |
| `postgres:15-alpine` (user `sidis`, health check) | `5432` | All five business services; the job creates the five databases with `psql` |
| `rabbitmq:3.12-management-alpine` (plain AMQP, user from `RABBITMQ_USERNAME`) | `5672` (and `15672` in `java-tests`) | All five business services |
| `redis:7-alpine` × 5 (`redis-aircraft`, `-maintenance`, `-airport`, `-flight`, `-route`, with health checks) | `6379`, `6382`, `6385`, `6388`, `6391` | One standalone Redis per service |
| `quay.io/keycloak/keycloak:26.0.7` (step `Iniciar Keycloak`, `docker run … start-dev --import-realm`, `keycloak/` mounted as the import folder) | `8180` | Gateway and services (JWKS, Client Credentials), E2E tests and Newman (password grant). Started with `docker run` because service containers cannot take a command. |

Both test jobs set job-level `env` with throwaway values for the five `<SERVICE>_SERVICE_CLIENT_SECRET`, the four `AISAFE_<USER>_PASSWORD`, `DB_USERNAME`/`DB_PASSWORD`, `RABBITMQ_USERNAME`/`RABBITMQ_PASSWORD` and `PKI_STORE_PASSWORD`; Keycloak, the containers, the services, the E2E tests and Newman read them from there. They only protect containers that live for the duration of the job. The code has no default for any of them, so a job without them fails.

Before starting Eureka and the gateway, both jobs run `bash pki/generate-certs.sh` (step `Gerar CA privada e certificados descartáveis`): the gateway always serves HTTPS with its certificate from the private CA (`PKI_KEYSTORE_LOCATION` and `PKI_TRUSTSTORE_LOCATION` point to `pki/out/`), since its old self-signed keystore was removed from the repository.

### 1.3. The `test` profile

Every module started in CI uses the Spring profile `test` (`application-test.properties`), which replaces the Docker addresses with `localhost`:

| Module | What the `test` profile sets |
| :--- | :--- |
| `discovery-service` | Has no `test` file; it runs with `node1` (`spring-boot:run -Dspring-boot.run.profiles=node1` in `java-tests`, `test,node1` in `postman-tests`). |
| `APIgateway` | Eureka on `http://localhost:8761/eureka/` and the five routes again. |
| Business services | PostgreSQL `localhost:5432/<service>_db`, Eureka on `localhost`, one RabbitMQ on `localhost:5672`, and a standalone Redis on the service's port (above). |

The `mtls` profile is **not** active in these jobs: the services listen on plain HTTP, the gateway reaches them with `http://` and RabbitMQ is used without TLS. mTLS is covered by the `mtls-tests` job (1.7).

Security is the same as in Docker: every module validates tokens from the job's Keycloak (`KEYCLOAK_ISSUER_URI` defaults to `http://localhost:8180/realms/aisafe`); the `test` profile does not relax any check.

In `java-tests` each module is started with `SPRING_PROFILES_ACTIVE=test ./mvnw spring-boot:run` from its folder, so the job compiles each module again instead of running the jars from `compile`.

### 1.4. Why the services are started

Two kinds of tests run in `./mvnw verify`:

* **End-to-end HTTP tests** (`support/GatewayHttpTest` in each module): they get a token from Keycloak (`support/KeycloakLogin`, password grant with client `aisafe-web`) and call the real gateway, which needs Keycloak, Eureka and the target services to be up. The default user is `admin`, except in `APIgateway` (`planner`).
* **Controller tests** with `MockMvc`: they run without the rest of the system and check the `@PreAuthorize` roles with `@WithMockUser`.
* **Security tests** (`SecurityTest/*JwtSecurityTest`, one per business service, plus `ServiceTokenTest` and `PrincipalPropagationTest` in `flight-service`): they sign RS256 tokens with a key created by the test (`TestJwts`) and run them through the production validator, so they check `401` (no token, expired, wrong issuer, wrong audience, unknown key), `403` (wrong role, `AUDITOR` writing, `SERVICE` on a user-only endpoint) and `200` without Keycloak; `ServiceTokenTest` fakes the Keycloak token endpoint with a local `HttpServer`.

* **Observability tests (#60):**
  * `flight-service` `TracingPropagationTest` (HTTP → RabbitMQ → listener in one trace) needs the job's broker.
  * `aircraft-service` `TracingGrpcPropagationTest`, `flight-service` `CentralizedLogsTest` and `SensitiveDataMaskingTest` are self-contained.
  * `aircraft-service` `ObservabilityHttpTest` (E2E) checks in the real Jaeger and Loki that a request through gateway → aircraft → route (gRPC) is one trace with logs of the three services, and that a JWT sent in the request never reaches either of them. `flight-service` `SfoSagaObservabilityHttpTest` (E2E) runs a real SFO: the Loki query by `sagaId` returns logs of route, airport and aircraft, and the R0 curfew compensation is one trace in Jaeger. The step `Iniciar Jaeger e Loki` starts `jaegertracing/jaeger:2.13.0` (`16686`, `4318`) and `grafana/loki:3.6.3` (`3100`, `loki/loki-config.yaml`) and waits for `/ready`. The job sets `JAEGER_QUERY_URL` and `LOKI_URL`; without them the test is skipped. Details in [`observability-tracing-and-logs.md`](observability-tracing-and-logs.md).
* **Health checks (#61):** `HealthProbesTest` in each of the five business services loads the service's real health groups with the `test` profile and the job's PostgreSQL, points RabbitMQ to a closed port, and checks that readiness answers `503` with `rabbit` `DOWN` and `db` `UP` while liveness answers `200`. The alert rules have their own `promtool` tests (`deploy/helm/sidis/files/alerts/sidis.rules.test.yml`), which run in the `helm-lint` job ([`observability-metrics-and-alerts.md`](observability-metrics-and-alerts.md), section 6.1).

`discovery-service` has a self-contained test (it starts its own server on a random port).

Consequences:

* Running `./mvnw verify` locally fails unless the whole system is running first (start it with `docker compose up` or each service by hand).
* The E2E tests need `AISAFE_<USER>_PASSWORD`; `SIDIS_BASE_URL`, `KEYCLOAK_TOKEN_URL` and `KEYCLOAK_CLIENT_ID` override the defaults.
* Locally the services need the `test` profile (or the Docker variables) and the same containers as CI.
* The 120-second wait is fixed: if a service takes longer to register, the first tests can fail with `503` from the gateway.
* The service logs are not uploaded as artifacts; `java-tests` prints their last 100 lines on failure, `postman-tests` does not.

### 1.5. Local run

The system was started locally the same way as `postman-tests` (same containers plus Keycloak, jars with `-Dspring.profiles.active=test`) on 2026-12-04: every module registered in Eureka and, on a fresh database, `SIDIS HTTP Tests` passed (76 requests, 57 assertions, 0 failures). The gateway needs up to 30 seconds after the services register before it routes to them (`503` until its Eureka cache refreshes); the fixed 120-second wait covers this.

### 1.6. Secret scanning (`secret-scan`)

* `.gitleaks.toml` extends the default gitleaks rules with `plaintext-credential-properties` (a `password`/`secret`/`cookie` key with a literal value in a `.properties` file) and `plaintext-credential-compose` (the same in `docker-compose*.yml` and `.env.example`). A value is accepted only if it starts with `$` (`${VAR}`).
* `.gitleaksignore` lists the historical findings (`commit:file:rule:line`) already removed in #59; the history was not rewritten. Only already-removed findings may be added there.
* `--redact` hides the values in the log.
* Run it locally before pushing: `gitleaks git . --config .gitleaks.toml --gitleaks-ignore-path .gitleaksignore --redact`.

Details: [`security-mtls-and-secrets.md`](security-mtls-and-secrets.md), section 6.

### 1.7. mTLS tests (`mtls-tests`)

The `Mtls*Test` classes create their own CAs and certificates in memory (BouncyCastle, test scope), so only `MtlsAmqpTest` needs the broker started by the job; it is skipped when `MTLS_AMQP_HOST` is not set. The job sets `MTLS_AMQP_HOST=localhost`, `MTLS_AMQP_TLS_PORT=5671`, `MTLS_AMQP_PLAIN_PORT=5672`, throwaway `RABBITMQ_USERNAME`/`RABBITMQ_PASSWORD` and `PKI_KEYSTORE_LOCATION` pointing to the generated `aircraft-service` keystore.

| Module | Test classes |
| :--- | :--- |
| `aircraft-service` | `MtlsRestTest`, `MtlsGrpcTest` (server and client), `MtlsAmqpTest` |
| `airport-service`, `flight-service` | `MtlsRestTest` |
| `maintenance-service` | `MtlsRestTest`, `MtlsGrpcClientTest` |
| `route-service` | `MtlsRestTest`, `MtlsGrpcServerTest` |

What each class checks: [`security-mtls-and-secrets.md`](security-mtls-and-secrets.md), section 7. The same tests also run in `java-tests` as part of `./mvnw verify`, except `MtlsAmqpTest`, which is skipped there.

---

### Contract tests

The contract tests run inside `./mvnw verify` (job `java-tests`), with no extra services. A failure fails CI, so CD does not run for that commit. The contracts are described in [`contracts/README.md`](../contracts/README.md).

In `java-tests`, the step `Gerar os pactos do consumidor` runs before the system is started, so a broken consumer pact fails the job early.

## 2. CD — `SIDIS Monorepo CD` (`cd.yml`)

### 2.1. Trigger

`workflow_run` of `SIDIS Monorepo CI` on `main`; runs only if CI succeeded and was started by a `push`. It builds the exact commit that CI tested.

### 2.2. Jobs

| Job | What it does |
| :--- | :--- |
| `push-images` | For each of the 7 modules, builds the multi-stage `Dockerfile` of the repository root (`--build-arg MODULE`) and pushes `ghcr.io/<owner>/<image>` with the tags `<short sha>` and `latest`. |
| `deploy` | Creates a temporary k3d cluster, imports the new images, creates the Kubernetes Secrets, installs the chart with `values.yaml` (the full environment, on a cluster with one server and two agents), checks the rollout of every Deployment and StatefulSet and runs `deploy/helm/sidis/tests/run-all.sh --postman`. |

The cluster is deleted when the job ends: the pipeline validates the deployment but does not keep a running environment.

The per-module Dockerfiles are still used by `docker compose` and by the local k3d instructions; they copy a JAR built outside Docker.

### 2.3. Setup

In **Settings → Secrets and variables → Actions**, create the secret `ENV_FILE` with the full contents of `.env` (see `.env.example`). GHCR access uses the automatic `GITHUB_TOKEN`.

---

## 3. How to Test

### 3.1. Locally (JDK 21, Docker, Helm)

```bash
./mvnw verify                                   # all tests
# contract tests only: first the consumer writes the pacts, then both sides are checked
./mvnw test -pl flight-service -am \
  -Dtest='*ConsumerPactTest' -Dsurefire.failIfNoSpecifiedTests=false
./mvnw test -pl aircraft-service,airport-service,flight-service,route-service -am \
  -Dtest='*ContractTest,*PactTest' -Dsurefire.failIfNoSpecifiedTests=false
docker build --build-arg MODULE=flight-service -t flight-service .
helm lint deploy/helm/sidis
```

### 3.2. In GitHub

A pull request to `main` runs CI only. CD runs after a push to `main`. To try CD without touching the group repository, use a fork: enable Actions, create the secret `ENV_FILE` and merge into the fork's `main`.

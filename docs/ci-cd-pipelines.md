# AISafe Flight Management System — CI/CD Pipelines

The repository has two GitHub Actions workflows in `.github/workflows/`: **CI** (`ci.yml`) checks that the whole system builds and passes its tests, and **CD** (`cd.yml`) turns a successful CI run into Docker images published on the project's GitHub page (GitHub Container Registry).

---

## 1. CI — `SIDIS Monorepo CI` (`ci.yml`)

### 1.1. Triggers

* `push` to `main` or to branch `1241008`.
* `pull_request` targeting `main`.
* A pull request with the label `documentation` skips `compile`, and therefore every job that depends on it.

### 1.2. Jobs

The workflow has three jobs on `ubuntu-latest` with JDK 21 (Temurin, Maven cache).

| Job | What it does |
| :--- | :--- |
| `compile` — Compilação Preliminar | `./mvnw clean package -DskipTests`. If any module does not compile, the workflow stops here (fail-fast) and the slower jobs never start. |
| `java-tests` — Build e Testes Java E2E | Needs `compile`. Runs the system on the runner and then `./mvnw verify` (see 1.3). Prints the last 100 lines of every service log if a step fails. |
| `postman-tests` — Testes de Integração Postman | Needs `compile`, runs in parallel with `java-tests`. Same service containers and databases; builds the jars and starts them with `java -Xmx256m -Dspring.profiles.active=test -jar ...` (discovery with `test,node1`), waits 120 s, installs Newman and runs `newman run "./docs/postman/SIDIS HTTP Tests.postman_collection.json" --insecure` with the seed user passwords passed as `--env-var` (`adminPassword`, `plannerPassword`, `engineerPassword`, `auditorPassword`). The global collection (`AISafe-Global-System`) is not run in CI. |

Both test jobs start the same service containers:

| Container | Host port | Used by |
| :--- | :--- | :--- |
| `postgres:15-alpine` (user `sidis`, health check) | `5432` | All five business services; the job creates the five databases with `psql` |
| `rabbitmq:3.12-management-alpine` | `5672` (and `15672` in `java-tests`) | All five business services |
| `redis:7-alpine` × 5 (`redis-aircraft`, `-maintenance`, `-airport`, `-flight`, `-route`, with health checks) | `6379`, `6382`, `6385`, `6388`, `6391` | One standalone Redis per service |
| `quay.io/keycloak/keycloak:26.0.7` (step `Iniciar Keycloak`, `docker run … start-dev --import-realm`, `keycloak/` mounted as the import folder) | `8180` | Gateway and services (JWKS, Client Credentials), E2E tests and Newman (password grant). Started with `docker run` because service containers cannot take a command. |

Both test jobs set job-level `env` with throwaway values for the five `<SERVICE>_SERVICE_CLIENT_SECRET` and the four `AISAFE_<USER>_PASSWORD`; Keycloak, the services, the E2E tests and Newman read them from there. They only protect the temporary Keycloak of the job.

### 1.3. The `test` profile

Every module started in CI uses the Spring profile `test` (`application-test.properties`), which replaces the Docker addresses with `localhost`:

| Module | What the `test` profile sets |
| :--- | :--- |
| `discovery-service` | Has no `test` file; it runs with `node1` (`spring-boot:run -Dspring-boot.run.profiles=node1` in `java-tests`, `test,node1` in `postman-tests`). |
| `APIgateway` | Eureka on `http://localhost:8761/eureka/` and the five routes again. |
| Business services | PostgreSQL `localhost:5432/<service>_db`, Eureka on `localhost`, one RabbitMQ on `localhost:5672`, and a standalone Redis on the service's port (above). |

Security is the same as in Docker: every module validates tokens from the job's Keycloak (`KEYCLOAK_ISSUER_URI` defaults to `http://localhost:8180/realms/aisafe`); the `test` profile does not relax any check.

In `java-tests` each module is started with `SPRING_PROFILES_ACTIVE=test ./mvnw spring-boot:run` from its folder, so the job compiles each module again instead of running the jars from `compile`.

### 1.4. Why the services are started

Two kinds of tests run in `./mvnw verify`:

* **End-to-end HTTP tests** (`support/GatewayHttpTest` in each module): they get a token from Keycloak (`support/KeycloakLogin`, password grant with client `aisafe-web`) and call the real gateway, which needs Keycloak, Eureka and the target services to be up. The default user is `admin`, except in `APIgateway` (`planner`).
* **Controller tests** with `MockMvc`: they run without the rest of the system and check the `@PreAuthorize` roles with `@WithMockUser`.
* **Security tests** (`SecurityTest/*JwtSecurityTest`, one per business service, plus `ServiceTokenTest` and `PrincipalPropagationTest` in `flight-service`): they sign RS256 tokens with a key created by the test (`TestJwts`) and run them through the production validator, so they check `401` (no token, expired, wrong issuer, wrong audience, unknown key), `403` (wrong role, `AUDITOR` writing, `SERVICE` on a user-only endpoint) and `200` without Keycloak; `ServiceTokenTest` fakes the Keycloak token endpoint with a local `HttpServer`.

`discovery-service` has a self-contained test (it starts its own server on a random port).

Consequences:

* Running `./mvnw verify` locally fails unless the whole system is running first (start it with `docker compose up` or each service by hand).
* The E2E tests need `AISAFE_<USER>_PASSWORD`; `SIDIS_BASE_URL`, `KEYCLOAK_TOKEN_URL` and `KEYCLOAK_CLIENT_ID` override the defaults.
* Locally the services need the `test` profile (or the Docker variables) and the same containers as CI.
* The 120-second wait is fixed: if a service takes longer to register, the first tests can fail with `503` from the gateway.
* The service logs are not uploaded as artifacts; `java-tests` prints their last 100 lines on failure, `postman-tests` does not.

### 1.5. Local run and remaining points

The system was started locally the same way as `postman-tests` (same containers plus Keycloak, jars with `-Dspring.profiles.active=test`) on 2026-12-04: every module registered in Eureka and, on a fresh database, `SIDIS HTTP Tests` passed (76 requests, 57 assertions, 0 failures). The gateway needs up to 30 seconds after the services register before it routes to them (`503` until its Eureka cache refreshes); the fixed 120-second wait covers this.

Remaining points:

* **Branch trigger.** The `push` trigger includes a personal branch (`1241008`).

---

## 2. CD — `SIDIS Monorepo CD` (`cd.yml`)

### 2.1. Trigger

* `workflow_run` of `SIDIS Monorepo CI`, type `completed`; the jobs run only if the CI conclusion is `success`.

### 2.2. Jobs

| Job | What it does |
| :--- | :--- |
| `build-services` | Checks out the code, builds every module with the Maven wrapper (`chmod +x mvnw && ./mvnw clean package -DskipTests`), lowercases the repository owner name, and uploads all `**/target/*.jar` files as the `maven-artifacts` artifact (kept 1 day). |
| `push-images` | Matrix over the 7 modules (`fail-fast: false`): downloads the jars, logs in to `ghcr.io` with `GITHUB_TOKEN`, builds `<module>/Dockerfile`, and pushes `ghcr.io/<owner>/<module>:latest`. |

The workflow declares `permissions: contents: read, packages: write`, which `GITHUB_TOKEN` needs to push to `ghcr.io`.

Every `Dockerfile` uses `eclipse-temurin:21-jre-alpine`, copies `target/*.jar` and runs it with `-Xmx256m`.

### 2.3. Published images

Images appear under **Packages** on the repository owner's GitHub page:

* `ghcr.io/<owner>/aircraft-service:latest`, `airport-service`, `discovery-service`, `flight-service`, `maintenance-service`, `route-service`. `auth-service` is no longer built (replaced by Keycloak, which uses the official `quay.io/keycloak/keycloak` image).

`docker-compose.yml` uses the same names (with `REPO_OWNER`) and a `build:` section, so `docker compose up` can pull the published images or build them locally.

### 2.4. Known limitations

* **Gateway image name.** The matrix entry is `APIgateway`, so the tag is `ghcr.io/<owner>/APIgateway:latest`. Docker image names must be lowercase, so this build is expected to fail; `docker-compose.yml` also expects `api-gateway`, not `APIgateway`.
* **Code that is built.** For `workflow_run` events, `actions/checkout` checks out the latest commit of the default branch (`main`), not the commit that the CI tested. A successful CI on a pull request or on branch `1241008` therefore republishes the current `main`.
* **Single tag.** Only `latest` is pushed, so previous images are overwritten and there is no version history.
* **Tests are not repeated.** CD builds with `-DskipTests` and relies on the CI result.

---

## 3. Using the Images in a Presentation

```bash
export REPO_OWNER=<github-owner-in-lowercase>
docker compose pull --ignore-pull-failures   # images that exist in GHCR
./mvnw clean package -DskipTests             # only needed for images that must be built locally
docker compose --profile pc<n> up -d         # on each PC, with .env filled from .env.example
```

Images that were not pulled are built from the local `Dockerfile`s, which copy `target/*.jar`, so the Maven build must run first. This is currently the case for the gateway (see section 2.4).

The system is then available through HAProxy at `https://192.168.137.1`, the Eureka dashboards at `http://<IP_PC1>:8761` and `http://<IP_PC3>:8762`, and the HAProxy dashboard at `http://192.168.137.1:8404/stats`. Pulling from GHCR may require `docker login ghcr.io` if the packages are private.

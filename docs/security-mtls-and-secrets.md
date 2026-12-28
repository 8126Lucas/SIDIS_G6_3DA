# AISafe Flight Management System — mTLS, Certificate Management and Secrets

This document describes how the internal traffic is encrypted and authenticated with **mutual TLS (mTLS)** signed by a **private CA** of the group, how certificates are generated, distributed and renewed, how passwords and keys are kept out of Git, and how CI checks both. It reflects WP4 issue #59.

Decisions: [ADR-009 (mTLS in the application vs service mesh)](architecture/decisions/ADR-009-mtls-in-application-vs-service-mesh.md) and [ADR-010 (Kubernetes Secrets vs Vault)](architecture/decisions/ADR-010-kubernetes-secrets-vs-vault.md). Authentication with tokens (Keycloak) is unchanged and still applies on top of mTLS: see [`global-network-and-ports.md`](global-network-and-ports.md), section 7.

---

## 1. What is encrypted

| Connection                                  | Protocol                                          | Server certificate                   | Client certificate                                      | Where it is configured                                                           |
|:--------------------------------------------|:--------------------------------------------------|:-------------------------------------|:--------------------------------------------------------|:---------------------------------------------------------------------------------|
| Client → HAProxy → gateway                  | HTTPS `:443` → `:7979/:7980` (TLS pass-through)   | gateway (`api-gateway`)              | not asked (`server.ssl.client-auth=none`)               | `APIgateway/.../application.properties`, `application-mtls.properties`           |
| Gateway → business services                 | HTTPS                                             | service                              | gateway (`api-gateway`)                                 | gateway `spring.cloud.gateway.server.webflux.httpclient.ssl.ssl-bundle=internal` |
| Service → service (REST, `RestClient`)      | HTTPS                                             | called service                       | calling service                                         | `GlobalRestClientConfig` (`aisafe.mtls.bundle`)                                  |
| Service → service (gRPC `:10081`, `:10131`) | gRPC over TLS (HTTP/2)                            | `aircraft-service` / `route-service` | calling service, **required** (`ClientAuth.REQUIRE`)    | `GrpcServerLifecycle`, `EurekaGrpcChannelManager`                                |
| Services → RabbitMQ                         | AMQPS `:5671` (host ports `5671`, `5675`, `5676`) | `rabbitmq`                           | calling service (`verify_peer`, `fail_if_no_peer_cert`) | `rabbitmq/20-tls.conf`, `spring.rabbitmq.ssl.*`                                  |
| Prometheus → gateway and services           | HTTPS (`/actuator/prometheus`)                    | gateway / service                    | `prometheus`                                            | `prometheus.yml` (`tls_config`)                                                  |
| Prometheus → RabbitMQ metrics (#61)         | HTTPS `:15691` (host ports `15691`, `15693`, `15694`) | `rabbitmq`                       | `prometheus` (`verify_peer`, `fail_if_no_peer_cert`)    | `rabbitmq/20-tls.conf` (`prometheus.ssl.*`), `prometheus.yml`                    |

Every business service runs its HTTP port with `server.ssl.client-auth=need`: a TLS client without a certificate of the group's CA is refused during the handshake, and a plain HTTP request to the port gets `400`. The JWT checks (`401`/`403`) happen afterwards, so a caller needs **both** a group certificate and a valid token.

**Not covered (still plain text):** Eureka (`8761/8762`), Keycloak (`8180`, dev mode), PostgreSQL (`5432`), Redis (`6379 - 6393`), the RabbitMQ management UI (`15672 - 15674`; the plain metrics listener `15692` is bound to `127.0.0.1` inside the container), the HAProxy stats page (`8404`), and the spans and logs sent over OTLP to Jaeger (`4318`) and Loki (`3100`) (#60; credentials are masked before sending, see [observability-tracing-and-logs.md](observability-tracing-and-logs.md)). See section 8.

### 1.1. Spring profiles

| Profile | Used by | Effect |
| :--- | :--- | :--- |
| `mtls` | every gateway and business-service container in `docker-compose.yml` (`SPRING_PROFILES_ACTIVE=docker,mtls`; gateway `mtls`) | Turns on everything in the table above for that component (`application-mtls.properties`). |
| `test` (CI E2E jobs) | `java-tests`, `postman-tests` | No `mtls`: services listen on plain HTTP and RabbitMQ on `5672`. The gateway is HTTPS in every profile, so CI still generates a throwaway CA for it (section 6). |

Without `mtls` the services behave as before #59 (HTTP, plain AMQP, gRPC without TLS), which is what the CI end-to-end jobs use.

### 1.2. How the application uses the certificates

All Java components read one Spring Boot **SSL bundle** called `internal`:

```properties
spring.ssl.bundle.jks.internal.keystore.location=${PKI_KEYSTORE_LOCATION:file:/pki/keystore.p12}
spring.ssl.bundle.jks.internal.keystore.password=${PKI_STORE_PASSWORD}
spring.ssl.bundle.jks.internal.truststore.location=${PKI_TRUSTSTORE_LOCATION:file:/pki/truststore.p12}
spring.ssl.bundle.jks.internal.truststore.password=${PKI_STORE_PASSWORD}
server.ssl.bundle=internal
server.ssl.client-auth=need          # business services; the gateway uses none
aisafe.mtls.bundle=internal          # read by the REST and gRPC client/server code
```

* **Keystore** (`keystore.p12`): the component's private key and certificate, plus the CA. It is presented as server certificate and as client certificate.
* **Truststore** (`truststore.p12`): only the private CA. Nothing signed by a public CA, or by another private CA, is accepted.
* **REST client:** `GlobalRestClientConfig` builds the load-balanced `RestClient` with `ClientHttpRequestFactorySettings.withSslBundle(...)` and the [WP3 timeouts](architecture/decisions/ADR-016-timeout-bulkhead-fallback.md).
* **gRPC server:** `GrpcServerLifecycle` (aircraft, route) uses `TlsServerCredentials` with the bundle's key and trust managers and `ClientAuth.REQUIRE`. The log line says `(mTLS)` or `(plaintext)`.
* **gRPC client:** `EurekaGrpcChannelManager` (aircraft, maintenance) uses `TlsChannelCredentials` with the same managers; without the bundle it falls back to `InsecureChannelCredentials`.
* **Eureka:** with `mtls`, instances register with `secure-port-enabled=true` and `non-secure-port-enabled=false`, so the gateway (`lb://`), the `RestClient` and Prometheus use `https://` automatically.
* **RabbitMQ:** `spring.rabbitmq.ssl.enabled=true`, `ssl.bundle=internal`, `ssl.verify-hostname=true`, addresses `${IP_PC5}:5671,${IP_PC5}:5675,${IP_PC3}:5676`.

---

## 2. Private CA and certificates

Everything is produced by `pki/generate-certs.sh` (bash + `openssl` + `keytool`) into `pki/out/`, which is in `.gitignore`. **No certificate, key or keystore is committed.**

| Item | Key | Validity | Notes |
| :--- | :--- | :--- | :--- |
| CA `SIDIS G6 3DA Internal CA` | RSA 4096 | 1825 days (5 years) | `basicConstraints=CA:TRUE, pathlen:0`, `keyCertSign, cRLSign` |
| Component certificates | RSA 2048 | 365 days (1 year) | `CN=<component>`, signed with SHA-256 |

| Component | Role | Extended key usage | Output files |
| :--- | :--- | :--- | :--- |
| `api-gateway`, `aircraft-service`, `airport-service`, `flight-service`, `maintenance-service`, `route-service` | server and client | `serverAuth, clientAuth` | `<c>.crt`, `<c>.key`, `keystore.p12` |
| `rabbitmq` | server only | `serverAuth` | `rabbitmq.crt`, `rabbitmq.key` (PEM) |
| `prometheus` | client only | `clientAuth` | `prometheus.crt`, `prometheus.key` (PEM) |

Plus `ca/ca.crt`, `ca/ca.key` and one shared `truststore.p12` (only the CA certificate).

### 2.1. Subject Alternative Names

Hostname verification is on everywhere (HTTPS, gRPC, AMQPS), so each certificate lists every name and address it can be reached by:

| SAN | Why |
| :--- | :--- |
| `DNS:<component>`, `DNS:<component>-1..3` | Docker Compose service and container names |
| `DNS:<component>.sidis`, `.sidis.svc`, `.sidis.svc.cluster.local` | Kubernetes Service names in namespace `sidis` (`K8S_NAMESPACE` overrides it) |
| `DNS:localhost`, `IP:127.0.0.1` | Local runs and tests |
| `IP:<IP_PC1> … IP:<IP_PC5>` (from `.env`) | Services register in Eureka **by IP** (`prefer-ip-address=true`), so callers connect to `https://<IP_PCn>:<port>` and the certificate must contain that IP. RabbitMQ is also reached by IP. |

Inspect a certificate: `openssl x509 -in pki/out/aircraft-service/aircraft-service.crt -noout -text`.

---

## 3. Generating the certificates

1. Fill in `.env` (copy of `.env.example`): the five `IP_PC1..IP_PC5` **and** `PKI_STORE_PASSWORD` (at least 6 characters, a `keytool` requirement).
2. Run from the repository root (Linux, macOS or Git Bash on Windows):

   ```bash
   bash pki/generate-certs.sh            # creates only what is missing
   bash pki/generate-certs.sh --force    # deletes pki/out and creates everything again, new CA included
   ```

3. The script ends by running `openssl verify` for every component against the CA.

`docker-compose.yml` mounts the files read-only:

| Container | Mounts |
| :--- | :--- |
| gateway, business services | `pki/out/<component>/keystore.p12` → `/pki/keystore.p12`, `pki/out/truststore.p12` → `/pki/truststore.p12` |
| `rabbitmq-1/2/3` | `rabbitmq/20-tls.conf` → `/etc/rabbitmq/conf.d/20-tls.conf`, `ca.crt`, `rabbitmq.crt`, `rabbitmq.key` → `/etc/rabbitmq/pki/` |
| `prometheus` | `ca.crt`, `prometheus.crt`, `prometheus.key` → `/etc/prometheus/pki/` |

The PEM keys of `rabbitmq` and `prometheus` are made world-readable (`644`) by the script because those images run as a non-root user; the Java keystores are protected by `PKI_STORE_PASSWORD`.

### 3.1. Five PCs: one CA for everyone

All PCs must trust **the same CA**. Generating certificates separately on each PC creates five different CAs, and every call between PCs is then refused.

1. On **one** PC, with the final IPs of all five PCs in `.env`, run `bash pki/generate-certs.sh`.
2. Copy `pki/out/` to the same path on the other four PCs (USB drive or `scp`). `ca/ca.key` is not needed by any container: leave it out of the copy and keep it only on the PC that generated it.
3. Every PC must use the **same `PKI_STORE_PASSWORD`** in its `.env`, because it opens the copied keystores.
4. Start each PC as usual: `docker compose --profile pc<n> up -d`.

If a PC's IP changes, the certificates no longer match it (section 4).

---

## 4. Renewal, rotation and revocation

| Situation | What to do |
| :--- | :--- |
| Check expiry | `openssl x509 -enddate -noout -in pki/out/<c>/<c>.crt` (components expire after 1 year, the CA after 5). |
| Renew one component, or a PC's IP changed | Delete `pki/out/<component>/` (for an IP change: every component folder), run the script again **on the PC that has `ca/ca.key`**. The existing CA is reused, so the other components keep working. Copy the new files to the PCs that use them and restart those containers. |
| Key of a component leaked | Same as above for that component. There is no CRL/OCSP: the old certificate stays valid for the CA until it expires, so if that matters rotate the CA. |
| CA key leaked, or CA expiring | `bash pki/generate-certs.sh --force` (new CA and all certificates), copy `pki/out/` to every PC and restart everything. Every old certificate stops being trusted at once. |
| Change `PKI_STORE_PASSWORD` | Change it in `.env` on every PC and run with `--force` (the keystores are encrypted with it). |

The services read the keystores only on startup: after replacing files, restart the containers.

---

## 5. Secrets outside Git

### 5.1. Rule

No password, key, client secret or cookie has a literal value in the repository. Configuration files only reference a variable, **without a default value**:

```properties
spring.datasource.username=${DB_USERNAME}
spring.datasource.password=${DB_PASSWORD}
spring.rabbitmq.username=${RABBITMQ_USERNAME}
spring.rabbitmq.password=${RABBITMQ_PASSWORD}
```

The real values live in `.env` (ignored by Git) on each PC; `.env.example` lists every variable empty. `docker-compose.yml` passes them to the containers with `${VAR}`.

| Variable | Used by |
| :--- | :--- |
| `PKI_STORE_PASSWORD` | `pki/generate-certs.sh`; gateway and services (SSL bundle) |
| `DB_USERNAME`, `DB_PASSWORD` | PostgreSQL container and the five services |
| `RABBITMQ_USERNAME`, `RABBITMQ_PASSWORD`, `RABBITMQ_ERLANG_COOKIE` | The three RabbitMQ containers and the five services |
| `KEYCLOAK_ADMIN_USER`, `KEYCLOAK_ADMIN_PASSWORD` | Keycloak (PC1) |
| `<SERVICE>_SERVICE_CLIENT_SECRET` (×5) | Keycloak realm import and each service (Client Credentials) |
| `AISAFE_ADMIN/PLANNER/ENGINEER/AUDITOR_PASSWORD` | Keycloak seed users, E2E tests, Newman |

Generate strong values with `openssl rand -hex 24`.

### 5.2. What was removed from Git in #59

* The gateway's self-signed `sidis-keystore.p12` and its password (the gateway now uses its certificate from the private CA).
* `sidis`/`guest` database and broker credentials in `application*.properties` and `docker-compose.yml`, and the hard-coded Erlang cookie.
* `security.jwt.secret` of the retired `auth-service` (now `${AUTH_JWT_SECRET}`).
* Old JWTs pasted in the `.http` request files (now the placeholder `COLAR_AQUI_UM_ACCESS_TOKEN_DO_KEYCLOAK`).
* The SQLite files `auth-service/auth.db` and `data/*.db` (no longer tracked; `*.db` and `/data/` are in `.gitignore`), together with `pki/out/`.

The Git **history was not rewritten** (shared repository), so those old values are still readable in old commits. They must be treated as public: never reuse them in `.env`.

### 5.3. Pitfalls

* A variable missing from `.env` is not caught on startup: Spring keeps the literal text `${DB_PASSWORD}` and the error appears only when the service connects (authentication failure in the logs).
* PostgreSQL applies `DB_USERNAME`/`DB_PASSWORD` **only when it creates** `./data/postgres`. With an existing volume, either keep the old credentials or delete the volume (data is lost).
* RabbitMQ creates `RABBITMQ_USERNAME` on its first start in the same way.

### 5.4. Kubernetes

The same `.env` and `pki/out/` feed the Kubernetes deployment. Nothing secret is in the Helm chart or in `values.yaml`; the choice of Kubernetes Secrets over Vault is in [ADR-010](architecture/decisions/ADR-010-kubernetes-secrets-vs-vault.md).

* **Creation:** `deploy/helm/sidis/scripts/create-secrets.sh` checks that every variable of the `.env` and every certificate exists, then creates or updates 14 Secrets with `kubectl create secret ... --dry-run=client -o yaml | kubectl apply -f -` (namespace `sidis`):
  * `pki-password` (`PKI_STORE_PASSWORD`);
  * `<service>-pki` for the gateway and the five services (`keystore.p12` + `truststore.p12`, mounted in `/pki`);
  * `rabbitmq-pki`, `prometheus-pki` and `grafana-pki` (PEM certificate, key and `ca.crt`);
  * `database-secret`, `rabbitmq-secret`, `application-secret` (Keycloak admin, client secrets, seed passwords) and `grafana-secret`.
* **The CA key stays out:** `pki/out/ca/ca.key` is never put in a Secret.
* **mTLS in the cluster:** the chart runs the services with the profiles `docker,mtls`. Each pod registers in Eureka with the **Service name** as hostname (`EUREKA_INSTANCE_HOSTNAME`, `PREFER_IP_ADDRESS=false`), which is in the certificate SANs, so hostname verification works although pod IPs change.
* **Rotation:** change the `.env` or renew the certificate (section 4), run the script again and restart the Deployments (`kubectl -n sidis rollout restart deployment`).
* Step-by-step guide: [deploy/README.md](../deploy/README.md#secrets-step-by-step); Secret table: [deployment guide, section 7.2](../deploy/docs/deployment.md#72-secrets).

---

## 6. Secret scanning in CI (gitleaks)

The `secret-scan` job of `ci.yml` runs on every CI trigger, independently of the build:

```bash
gitleaks git . --config .gitleaks.toml --gitleaks-ignore-path .gitleaksignore --redact --verbose --no-banner
```

* Gitleaks **8.30.1**, downloaded as a binary; `actions/checkout` with `fetch-depth: 0`, so **every commit** of the history is scanned, not only the last one.
* `.gitleaks.toml` extends the default gitleaks rules (keys, tokens, JWTs, private keys, …) with two project rules:
  * `plaintext-credential-properties`: a `*password*`, `*secret*` or `*cookie*` key in a `.properties` file whose value does not start with `$`.
  * `plaintext-credential-compose`: the same in `docker-compose*.yml` and `.env.example`.
* `.gitleaksignore` lists the fingerprints (`commit:file:rule:line`) of the historical findings already handled in section 5.2. Only old, already-removed findings may be added there, never a new secret.
* `--redact` keeps the values out of the job log.

Run it locally before pushing (download the binary for your OS from the gitleaks releases page):

```bash
gitleaks git . --config .gitleaks.toml --gitleaks-ignore-path .gitleaksignore --redact
gitleaks dir . --config .gitleaks.toml --redact      # also scans uncommitted files
```

The CI test jobs need credentials too; they use throwaway values in the job `env` (`ci-pki-password`, `ci-rabbit-password`, …) that only protect containers that live for the duration of the job, and they generate their own CA with `bash pki/generate-certs.sh`.

---

## 7. Tests

### 7.1. Automated (`Mtls*Test`, job `mtls-tests`)

Each test creates its own CA, a second "rogue" CA and certificates in memory (BouncyCastle `bcpkix-jdk18on`, test scope; helper `TestPki` in each module), so they need no files and no Docker, except the AMQP test.

| Class | Module(s) | What it proves |
| :--- | :--- | :--- |
| `MtlsRestTest` | all five services | Starts the real web server with the `mtls` profile: no client certificate → handshake fails; certificate from another CA → fails; group certificate → `200`; plain HTTP → `400`; the service's own `RestClient` (`GlobalRestClientConfig`) reaches the server. |
| `MtlsGrpcTest` | `aircraft-service` | Real `GrpcServerLifecycle` and `EurekaGrpcChannelManager`: the channel manager reaches the server; plaintext, no certificate and other-CA clients get `UNAVAILABLE`; the channel manager refuses a server whose certificate it does not trust. |
| `MtlsGrpcServerTest` | `route-service` | Real route `GrpcServerLifecycle` + `JwtGrpcServerInterceptor`: group client succeeds; plaintext, no certificate and other-CA clients get `UNAVAILABLE`. |
| `MtlsGrpcClientTest` | `maintenance-service` | Real maintenance `EurekaGrpcChannelManager`: reaches a server of the group CA, refuses a server of another CA. |
| `MtlsAmqpTest` | `aircraft-service` | Against a real broker with `rabbitmq/20-tls.conf`: plain port refused; TLS without certificate refused; other-CA certificate refused; group certificate with hostname verification connects. Runs only when `MTLS_AMQP_HOST` is set. |

The CI job `mtls-tests` generates a throwaway CA, starts `rabbitmq:3.12-management-alpine` with the project's `20-tls.conf`, and runs:

```bash
./mvnw -B test -pl aircraft-service,airport-service,flight-service,maintenance-service,route-service \
  -Dtest='Mtls*Test' -Dsurefire.failIfNoSpecifiedTests=false
```

Result on 2026-12-15 (local run with the same command): 40 tests, 0 failures. Weakening the configuration on purpose (`client-auth=none`, gRPC `ClientAuth.OPTIONAL`, AMQP against a plain broker) makes the matching tests fail.

### 7.2. Manual checks on a running system

```bash
# No client certificate: the handshake is refused (alert "certificate required")
openssl s_client -connect <IP_PC2>:8081 -CAfile pki/out/ca/ca.crt </dev/null

# With a group certificate: handshake OK, then the request still needs a token
curl --cacert pki/out/ca/ca.crt \
     --cert pki/out/aircraft-service/aircraft-service.crt --key pki/out/aircraft-service/aircraft-service.key \
     https://<IP_PC2>:8081/actuator/health

# RabbitMQ: 5672 closed, 5671 needs a client certificate
openssl s_client -connect <IP_PC5>:5671 -CAfile pki/out/ca/ca.crt \
     -cert pki/out/aircraft-service/aircraft-service.crt -key pki/out/aircraft-service/aircraft-service.key </dev/null
```

On Windows, `curl.exe` uses Schannel and does not accept PEM client keys; use `openssl s_client` (Git Bash) instead. The service logs show `gRPC server started on port … (mTLS)` and Prometheus (`http://<IP_PC1>:9090/targets`) shows every target `UP` with `https` URLs.

Verified on 2026-12-15 on one machine with the `mtls` profile: gateway → services, service → service over REST and gRPC (aircraft → route, maintenance → aircraft), all five services connected to RabbitMQ over TLS 1.3, Prometheus scraping every component over mTLS.

---

## 8. Known limitations

* **Kubernetes Secrets are only base64 in etcd.** They are not encrypted at rest in the local k3d cluster, and anyone with `get secrets` on the namespace can read them (ADR-010).
* **Only part of the traffic is encrypted** (section 1): Eureka, Keycloak, PostgreSQL, Redis, the RabbitMQ management UI, the HAProxy stats page and OTLP (spans and logs to Jaeger and Loki) are still plain text.
* **No revocation** (no CRL/OCSP) and **no automatic renewal**: certificates are renewed by hand (section 4) and every component must be restarted to load them.
* **Not tested end to end:** `docker compose` across the five real PCs, the `mtls-tests` CI job on GitHub (CI runs only on `push` to `main`/`1241008` or pull requests to `main`), and the Postman collections against an `mtls` system.
* **Clients of the API** (Postman, Newman, browser) see the gateway's certificate from the private CA: import `pki/out/ca/ca.crt` as trusted, or keep SSL verification off (`-k`/`--insecure`).
* **Old secrets stay in the Git history** (section 5.2).

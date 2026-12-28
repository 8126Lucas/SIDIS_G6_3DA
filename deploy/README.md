## Kubernetes (k3d + Helm)
The system also runs on a local Kubernetes cluster with one Helm chart (`deploy/helm/sidis`):
every service has two replicas, ConfigMaps/Secrets, liveness and readiness probes, and resource
requests and limits. Prometheus and Grafana are included, with the dashboards and alert rules of #61
(`files/dashboards/`, `files/alerts/`), plus Jaeger (traces) and Loki (logs) for the distributed
tracing and centralized logs of #60.

See the [Kubernetes deployment guide](docs/deployment.md).

### Quick start

1. Generate the private CA and service certificates:
   ```bash
   bash pki/generate-certs.sh
   ```

2. Create the Kubernetes Secrets from `.env` and the generated certificates:
   ```bash
   bash deploy/helm/sidis/scripts/create-secrets.sh
   ```

3. Install the Helm chart:
   ```bash
   helm install sidis deploy/helm/sidis -n sidis --create-namespace
   ```

### Secrets step by step

No password, client secret or private key is in the chart or in `values.yaml`. Everything comes from a local
`.env` and from the certificates in `pki/out/`, both ignored by Git, through `create-secrets.sh`
(details in [deployment guide, section 7.2](docs/deployment.md#72-secrets)).

1. **Prerequisites:** `kubectl` pointing at the cluster (`kubectl config current-context`), `bash`,
   `openssl` and `keytool` (from a JDK; the script uses it to check the keystores).
2. **Fill in the `.env`** in the repository root:
   ```bash
   cp .env.example .env
   openssl rand -hex 24    # one strong value per secret
   ```
   The script stops with an error if any of these is empty: `PKI_STORE_PASSWORD`, `DB_USERNAME`/`DB_PASSWORD`,
   `RABBITMQ_USERNAME`/`RABBITMQ_PASSWORD`/`RABBITMQ_ERLANG_COOKIE`, `KEYCLOAK_ADMIN_USER`/`KEYCLOAK_ADMIN_PASSWORD`,
   the five `<SERVICE>_SERVICE_CLIENT_SECRET`, the four `AISAFE_<USER>_PASSWORD` and
   `GF_SECURITY_USER`/`GF_SECURITY_PASSWORD`. Use new values: the old ones (`sidis`, `guest`, …) are still in the Git history.
3. **Generate the certificates** (`bash pki/generate-certs.sh`) with the same `PKI_STORE_PASSWORD` as the `.env`.
   The SANs already contain the Kubernetes Service names (`<service>`, `<service>.sidis.svc.cluster.local`).
4. **Create the Secrets:** `bash deploy/helm/sidis/scripts/create-secrets.sh` (namespace `sidis`, or `K8S_NAMESPACE=...`).
   It validates the `.env` and the certificates first, and creates nothing if something is missing.
5. **Check them** without showing the values:
   ```bash
   kubectl -n sidis get secrets                          # the 14 of the script (plus sh.helm.release.* after install)
   kubectl -n sidis describe secret application-secret   # key names and sizes only
   ```
   The CA private key (`pki/out/ca/ca.key`) is never copied into the cluster.
6. **Rotate** a password, a client secret or a certificate:
   ```bash
   # 1. change the value in .env, or renew the certificate (security-mtls-and-secrets.md, section 4)
   # 2. re-apply the Secrets: create-secrets.sh uses "kubectl apply", so it updates them in place
   bash deploy/helm/sidis/scripts/create-secrets.sh
   # 3. restart what uses them: Secrets are read only at start (environment variables and /pki files)
   kubectl -n sidis rollout restart deployment   # gateway, services, RabbitMQ, Keycloak, Prometheus, Grafana
   ```
   * Client secrets and seed passwords: Keycloak runs in dev mode and imports `realm-aisafe.json` at every start,
     filling the placeholders from `application-secret`, so restarting it with the services applies the new values.
   * PostgreSQL applies `DB_PASSWORD` only when its volume is created (as in Compose).
   * A new CA (`generate-certs.sh --force`) needs every component restarted at the same time.
   * Certificates are valid for 1 year: see [security-mtls-and-secrets.md, section 4](../docs/security-mtls-and-secrets.md#4-renewal-rotation-and-revocation).

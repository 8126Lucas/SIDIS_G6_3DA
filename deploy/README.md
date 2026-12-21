## Kubernetes (k3d + Helm)
The system also runs on a local Kubernetes cluster with one Helm chart (`deploy/helm/sidis`):
every service has two replicas, ConfigMaps/Secrets, liveness and readiness probes, and resource
requests and limits. Prometheus and Grafana are included, plus Jaeger (traces) and Loki (logs) for
the distributed tracing and centralized logs of #60.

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
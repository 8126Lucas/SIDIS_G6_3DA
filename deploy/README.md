## Kubernetes (k3d + Helm)
The system also runs on a local Kubernetes cluster with one Helm chart (`deploy/helm/sidis`):
every service has two replicas, ConfigMaps/Secrets, liveness and readiness probes, and resource
requests and limits. Prometheus and Grafana are included. See [docs/kubernetes-deployment.md](docs/kubernetes-deployment.md).

Quick start: `helm install sidis deploy/helm/sidis -n sidis --create-namespace`
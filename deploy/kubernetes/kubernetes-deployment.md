# Kubernetes Deployment (k3d + Helm)

This document describes how the AISafe Flight Management System (SIDIS) runs on a local Kubernetes cluster. It replaces the five-PC `docker-compose.yml` layout described in [global-network-and-ports.md](global-network-and-ports.md) for local execution: the whole system runs on one machine, and the Kubernetes scheduler decides where each pod runs.

The deployment is a single Helm chart in `deploy/helm/sidis`. Installing it creates every component below, so the environment is reproducible with one command.

---

## 1. What changed compared to docker-compose

| docker-compose (5 PCs)                       | Kubernetes (this chart)                                                                  |
|:---------------------------------------------|:-----------------------------------------------------------------------------------------|
| Profiles `pc1` … `pc5`, services `-1` / `-2` | No profiles. Each service is a Deployment with `replicas: 2`.                            |
| `${IP_PCx}` in every address                 | Service DNS names (`postgresql`, `rabbitmq`, `keycloak`, `redis-aircraft`, …).           |
| `EUREKA_INSTANCE_IP_ADDRESS=${IP_PCx}`       | Pod IP, injected with the downward API (`status.podIP`).                                 |
| Two ports per service (`8081`, `8082`)       | One port per service. Both replicas use the same port, in different pods.                |
| `.env` file                                  | `ConfigMap` objects (configuration) and `Secret` objects (passwords and client secrets). |
| HAProxy on PC1                               | `kubectl port-forward` to the API Gateway (TODO Ingress yet, see section 12).            |
| Three Redis nodes per service                | A three-node Redis Cluster per service (3 masters, no replicas).                         |
| Three independent RabbitMQ brokers           | One RabbitMQ broker.                                                                     |

---

## 2. Components and replicas

| Component              | Kind        | Replicas | Port(s)                        | Notes                                                  |
|:-----------------------|:------------|:---------|:-------------------------------|:-------------------------------------------------------|
| `aircraft-service`     | Deployment  | 2        | `8081`, gRPC `10081`           | PostgreSQL `aircraft_db`, Redis `redis-aircraft`       |
| `airport-service`      | Deployment  | 2        | `8091`                         | PostgreSQL `airport_db`, Redis `redis-airport`         |
| `flight-service`       | Deployment  | 2        | `8111`                         | PostgreSQL `flight_db`, Redis `redis-flight`           |
| `maintenance-service`  | Deployment  | 2        | `8121`, gRPC `10121`           | PostgreSQL `maintenance_db`, Redis `redis-maintenance` |
| `route-service`        | Deployment  | 2        | `8131`, gRPC `10131`           | PostgreSQL `route_db`, Redis `redis-route`             |
| `api-gateway`          | Deployment  | 2        | `7979` (HTTPS), `7980` (HTTPS) | Validates the JWT and routes through Eureka (`lb://`)  |
| `discovery-node1`      | Deployment  | 1        | `8761`                         | Eureka node 1 (peer of node 2)                         |
| `discovery-node2`      | Deployment  | 1        | `8762`                         | Eureka node 2 (peer of node 1)                         |
| `keycloak`             | Deployment  | 1        | `8180`                         | Realm `aisafe`, imported at start                      |
| `postgresql`           | StatefulSet | 1        | `5432`                         | Five databases created by `init.sql`; 1 Gi volume      |
| `rabbitmq`             | Deployment  | 1        | `5672`, `15672`                | Events for the CQRS projections                        |
| `redis-<service>` (×5) | Deployment  | 3 each   | `6379`                         | Read model of each service                             |
| `prometheus`           | Deployment  | 1        | `9090`                         | Scrapes pods through annotations                       |
| `grafana`              | Deployment  | 1        | `3000`                         | Datasource `Prometheus` provisioned                    |

The two Eureka nodes are the high-availability unit of the discovery service: they replicate each other's registry, exactly as `discovery-node1` and `discovery-node2` did on PC1 and PC3. The other components that keep state (PostgreSQL, Redis, Keycloak, RabbitMQ) run with one replica; running them with several would need real replication, which is outside the scope of the local environment.

Each pod of a business service gets its own `ClusterIP` Service entry point through the shared Service of its Deployment, so callers use `aircraft-service:8081` and Kubernetes spreads the connections over the ready pods. Service-to-service calls through Eureka use the pod IP of each instance.

---

## 3. Prerequisites

| Tool    | Used for                                          |
|:--------|:--------------------------------------------------|
| Docker  | Builds the images; runs the k3d cluster           |
| k3d     | Local Kubernetes cluster (k3s inside Docker)      |
| kubectl | Talks to the cluster                              |
| Helm 3  | Installs the chart                                |
| JDK 21  | Builds the JARs (`mvn clean package -DskipTests`) |

Docker must be usable without `sudo` (the user must be in the `docker` group, and the session restarted after adding it). Check with `docker ps`.

Memory: the full environment (12 JVMs for the services plus infrastructure and monitoring) needs almost 8 GB of RAM with a swap need of 4GB. Use the light variant (section 6) on smaller machines.

---

## 4. Repository layout

```
deploy/helm/sidis/
├── Chart.yaml
├── values.yaml            # full environment (2 replicas)
├── values-local.yaml      # light environment (1 replica, lower requests) 
├──tests/
│   ├── smoke-test.sh          # Keycloak + gateway + roles check
│   ├── test-replicas.sh       # replicas, Eureka registration, load distribution
│   └── run-postman.sh         # Postman collection (Newman) against the cluster
├── files/
│   └── realm-aisafe.json  # copy of keycloak/realm-aisafe.json
└── templates/
    ├── _helpers.tpl
    ├── config.yaml        # application-config + database-secret + application-secret
    ├── services.yaml      # the five services and the gateway (ConfigMap, Deployment, Service)
    ├── discovery.yaml     # Eureka nodes
    ├── postgresql.yaml
    ├── redis.yaml
    ├── rabbitmq.yaml
    ├── keycloak.yaml
    ├── monitoring.yaml    # Prometheus and Grafana
    └── NOTES.txt
```

`files/realm-aisafe.json` must be kept in sync with `keycloak/realm-aisafe.json`.

---

## 5. Build the images and create the cluster

```bash
# 1. Cluster (once)
k3d cluster create sidis-local --servers 1 --agents 2 -p "8080:80@loadbalancer"
kubectl config current-context        # k3d-sidis-local

# 2. JARs
chmod +x mvnw
./mvnw clean package -DskipTests

# 3. Images, imported into the cluster nodes
for m in discovery-service aircraft-service airport-service flight-service maintenance-service route-service; do
  docker build -t $m:latest ./$m && k3d image import $m:latest -c sidis-local || break
done
docker build -t api-gateway:latest ./APIgateway && k3d image import api-gateway:latest -c sidis-local

# 4. Init container image used to wait for dependencies
docker pull busybox:1.36 && k3d image import busybox:1.36 -c sidis-local
```

The cluster cannot see the local Docker images, so every image must be imported again after it is rebuilt (`k3d image import`), followed by `kubectl rollout restart deploy/<name>`.

To use images from the GitHub Container Registry instead of local ones, set the registry: `--set image.registry=ghcr.io/<owner>`.

---

## 6. Install, upgrade and remove

```bash
# Full environment (2 replicas per service) - this is the reference deployment
helm install sidis deploy/helm/sidis -n sidis --create-namespace

# Light environment for daily development (1 replica)
helm upgrade sidis deploy/helm/sidis -n sidis -f deploy/helm/sidis/values-local.yaml

# Back to the full environment
helm upgrade sidis deploy/helm/sidis -n sidis

# Remove everything (the PostgreSQL volume is kept until deleted)
helm uninstall sidis -n sidis
kubectl -n sidis delete pvc --all
```

All pods start at the same time. An init container (`wait-for-dependencies`) holds each business service until Eureka and Keycloak answer (and PostgreSQL and RabbitMQ, for services with a database), so a full start takes about 3 to 5 minutes. Check progress with `kubectl -n sidis get pods -w`.

When starting a heavy environment on a small machine, start in phases: `--set defaults.replicas=0` brings up only the infrastructure; raise it to `1` and then to `2` once the previous step is `1/1`.

---

## 7. Configuration

### 7.1. ConfigMaps

| ConfigMap               | Used by                  | Content                                                                                                                  |
|:------------------------|:-------------------------|:-------------------------------------------------------------------------------------------------------------------------|
| `application-config`    | every business service and the gateway | Spring profile `docker`, Eureka URLs, RabbitMQ address, Keycloak issuer URI, actuator probe settings, Eureka timings |
| `<service>-config`      | the service itself       | `SERVER_PORT`, `SPRING_DATASOURCE_URL`, `SPRING_REDIS_CLUSTER_NODES`                                                     |
| `keycloak-realm`        | Keycloak                 | The `aisafe` realm, mounted in `/opt/keycloak/data/import`                                                               |
| `postgres-init`         | PostgreSQL               | `init.sql` that creates the five databases (runs only on the first start of an empty volume)                             |
| `prometheus-config`     | Prometheus               | Scrape configuration                                                                                                     |
| `grafana-datasources`   | Grafana                  | Provisioned `Prometheus` datasource                                                                                      |

Each service loads `application-config` and its own `<service>-config` with `envFrom`, so Spring properties are overridden through environment variables, with no change to the application code.

### 7.2. Secrets

| Secret               | Content                                                                              |
|:---------------------|:-------------------------------------------------------------------------------------|
| `database-secret`    | PostgreSQL user and password (`SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `POSTGRES_PASSWORD`) |
| `application-secret` | The five Keycloak client secrets, the Keycloak admin account and the four seed user passwords |

The values in `values.yaml` are development defaults. Do not commit real secrets: override them with `--set secrets.application.<KEY>=...` or `-f values-secret.yaml` (kept outside the repository).

### 7.3. Eureka timing

To shorten the time a dead pod stays in the registry (pods change IP at every rollout), the chart sets: lease renewal `10 s`, lease expiration `30 s`, registry fetch `10 s`, load-balancer cache `5 s`; and, on the Eureka servers, self-preservation off and eviction every `5 s`. These are local-environment settings; the defaults of Eureka suit a production network better.

---

## 8. Probes, resources and health

| Probe       | Endpoint                          | Behaviour                                                              |
|:------------|:----------------------------------|:-----------------------------------------------------------------------|
| `startup`   | `/actuator/health/liveness`       | Checked every 5 s, tolerates up to 6 minutes (JVM start under load)    |
| `liveness`  | `/actuator/health/liveness`       | Restarts the container if it stops answering                           |
| `readiness` | `/actuator/health/readiness`      | Removes the pod from the Service until it is ready                     |

The API Gateway serves HTTPS, so its probes use `scheme: HTTPS`. The infrastructure uses native probes: `pg_isready` (PostgreSQL), `redis-cli ping` and `cluster info` (Redis), `rabbitmq-diagnostics` (RabbitMQ), Keycloak's management port `9000` (`/health/started`, `/health/live`, `/health/ready`), and the health endpoints of Prometheus and Grafana.

Every container has CPU and memory `requests` and `limits` (`defaults.resources` for the business services: request `150m` / `256Mi`, limit `1000m` / `512Mi`). The JVM runs with `-Xmx256m` (from the Dockerfile), `-XX:TieredStopAtLevel=1` and `-XX:+UseSerialGC` (from `JAVA_TOOL_OPTIONS`) to start faster and use less memory.

---

## 9. Access from the host

Nothing is published outside the cluster. Use `kubectl port-forward` (it blocks the terminal; open one per terminal or send it to the background with `&`):

| What                | Command                                                      | URL                                    |
|:--------------------|:-------------------------------------------------------------|:---------------------------------------|
| API Gateway (HTTPS) | `kubectl -n sidis port-forward svc/api-gateway 7979:7979`    | `https://localhost:7979` (self-signed) |
| Keycloak            | `kubectl -n sidis port-forward svc/keycloak 8180:8180`       | `http://localhost:8180`                |
| Eureka              | `kubectl -n sidis port-forward svc/discovery-node1 8761:8761`| `http://localhost:8761`                |
| Prometheus          | `kubectl -n sidis port-forward svc/prometheus 9090:9090`     | `http://localhost:9090/targets`        |
| Grafana             | `kubectl -n sidis port-forward svc/grafana 3000:3000`        | `http://localhost:3000` (admin / see values) |

Keycloak's hostname is fixed to `http://keycloak:8180`, so every token has the issuer `http://keycloak:8180/realms/aisafe`, which is also what the services expect. To use the Keycloak admin console in a browser, add `127.0.0.1 keycloak` to `/etc/hosts`. Token requests with `curl` against `localhost:8180` work without it.

Stop all port-forwards with `pkill -f "kubectl.*port-forward"`.

---

## 10. Verification

### 10.1. Deploy Base test

```bash
./deploy/helm/sidis/tests/smoke-test.sh
```

| Check                                        | Expected |
|:---------------------------------------------|:---------|
| Keycloak realm `aisafe` answers              | `200`    |
| Token for user `planner`                     | issued   |
| Gateway without token                        | `401`    |
| Gateway with the `planner` token             | `200`    |
| `planner` on an `ADMIN`/`AUDITOR` endpoint   | `403`    |

Together these prove the chain Keycloak → gateway → Eureka → service → PostgreSQL / Redis, and the role rules of [security-access-matrix.md](security-access-matrix.md).

### 10.2. Replicas, registration and load distribution

```bash
./deploy/helm/sidis/tests/test-replicas.sh
```

It checks that each service has `2/2` ready replicas on the nodes, that each service has two instances (two different pod IPs) in Eureka, and that requests through the gateway reach both pods of `aircraft-service` (per-pod request counters read from Prometheus).

### 10.3. Resilience

Delete one pod of a service and keep calling it through the gateway:

```bash
kubectl -n sidis delete pod $(kubectl -n sidis get pod -l app=aircraft-service -o name | head -1)
```

The service keeps answering through the other replica. For a few seconds some requests may fail (`500` or `503`), because the gateway still holds the dead pod in its load-balancer cache until the next refresh (about 10 seconds with the settings of section 7.3). The replacement pod is created by the Deployment and becomes ready after its startup probe passes.

Note: A more stream-line test will be developed later

### 10.4. Observability

Prometheus scrapes each pod of the business services and the gateway (annotations `prometheus.io/scrape`, `path`, `port`, `scheme`) and the two Eureka nodes. In `http://localhost:9090/targets` all 8 target groups must be `UP`. In Grafana, the `Prometheus` datasource is ready; importing dashboard `4701` (JVM Micrometer) gives a JVM overview. Useful queries:

| Query                                                                       | Shows                        |
|:----------------------------------------------------------------------------|:-----------------------------|
| `up`                                                                        | Scrape status of each target |
| `jvm_memory_used_bytes{area="heap"}`                                        | Heap per pod                 |
| `process_cpu_usage`                                                         | CPU per JVM                  |
| `sum by (pod) (http_server_requests_seconds_count{app="aircraft-service"})` | Requests handled per pod     |

---

## 11. Running the API tests against the cluster

The Postman collection (`docs/postman`) is the same one used by the CI pipeline. Run it with Newman against the cluster:

```bash
./deploy/helm/sidis/tests/run-postman.sh
```

The script opens the port-forwards the collection needs (gateway `7979`, Keycloak `8180`, Eureka `8761`), runs `newman` with `--insecure` and the seed user passwords of `values.yaml`, and closes the port-forwards at the end.

The collection creates data, so a second run against the same databases can fail on duplicates. To start from empty databases:

```bash
helm uninstall sidis -n sidis
kubectl -n sidis delete pvc --all
helm install sidis deploy/helm/sidis -n sidis
```

The Java end-to-end tests (`./mvnw verify`, Spring profile `test`) are written for processes running on `localhost` and are still executed by the CI pipeline, not against the cluster: the Redis nodes announce pod IPs that are not reachable from outside the cluster.

---

## 12. Troubleshooting

| Symptom                                          | Cause and fix                                                                                                                                  |
|:-------------------------------------------------|:-----------------------------------------------------------------------------------------------------------------------------------------------|
| `permission denied ... docker.sock`              | The user is not in the `docker` group of the current session. Log out and in, or use `newgrp docker`.                                          |
| `ErrImagePull` / `ImagePullBackOff`              | The image was not imported. Run `k3d image import <image>:latest -c sidis-local` (also for `busybox:1.36`).                                    |
| Pods stay in `Init:0/1`                          | A dependency (Eureka, Keycloak, PostgreSQL or RabbitMQ) is not ready. `kubectl -n sidis logs <pod> -c wait-for-dependencies` names it.         |
| `CrashLoopBackOff` right after install           | Services started before their dependencies. Wait for the init containers; check `kubectl -n sidis logs <pod> --previous`.                      |
| Startup probe `404`                              | The service has no `spring-boot-starter-actuator`, or the health probes are not enabled.                                                       |
| `500 Unable to connect to Redis`                 | The Redis instance is not in cluster mode. Check `kubectl -n sidis exec deploy/redis-aircraft -- redis-cli cluster info` (`cluster_state:ok`). |
| `500` / `503` for 1 to 2 minutes after a rollout | The gateway still holds the IP of a pod that no longer exists (Eureka cache). Wait, then retry.                                                |
| `database "x_db" does not exist`                 | `init.sql` only runs on an empty volume. Delete the PVC and the pod (`kubectl -n sidis delete pvc --all`).                                     |
| Pods `OOMKilled` or the machine swaps heavily    | Not enough memory. Use `values-local.yaml` (1 replica) or increase the swap.                                                                   |
| `address already in use` on a port-forward       | An old port-forward is still running: `pkill -f "kubectl.*port-forward"`.                                                                      |

---

## 13. Known limitations

- **No Ingress.** Access is through `kubectl port-forward`. HAProxy of the five-PC setup has no counterpart; the gateway keeps its own TLS (self-signed certificate).
- **Redis.** Each Redis runs in cluster mode with a single node owning all 16384 slots, because the services use the cluster client of Lettuce. There is no persistence (`appendonly no`): if a Redis restarts, its read model is rebuilt only from new RabbitMQ events.
- **RabbitMQ.** One broker, no clustering, no persistent volume.
- **PostgreSQL.** One instance with a 1 Gi volume and no replication.
- **Keycloak.** Dev mode, embedded store, HTTP. The realm is re-imported at every start, and changes made in the admin console are lost on restart.
- **Eureka.** Two nodes with self-preservation disabled and short leases, which is convenient locally but not suited to an unreliable network.
- **Secrets.** `values.yaml` holds development values. Real secrets must be supplied at install time and never committed.
- **Failure window.** After a pod is lost or replaced, requests routed to its old IP can fail for a few seconds (section 10.3). Removing that window would need retries in the gateway.
- **Single node host.** The k3d cluster runs on one machine, so node-level failures are not covered by the replicas.

---

## 14. CI/CD

The existing `ci.yml` and `cd.yml` workflows are still unchanged: CI compiles and runs the end-to-end and Postman tests on the runner, and CD publishes the images to GHCR. Deploying to a cluster reachable from the runner (or a CI job that creates a throw-away k3d cluster and runs `helm install --wait`) is a possible next step.
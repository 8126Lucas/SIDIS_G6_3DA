# Kubernetes Deployment (k3d + Helm)

This document describes how the AISafe Flight Management System (SIDIS) runs on a local Kubernetes cluster. It replaces the five-PC `../docker-compose.yml` layout described in [global-network-and-ports.md](global-network-and-ports.md) for local execution: the whole system runs on one machine, and the Kubernetes scheduler decides where each pod runs.

The deployment is a single Helm chart in `helm/sidis`. Installing it creates every component below, so the environment is reproducible with one command.

---

## 1. What changed compared to docker-compose

| docker-compose (5 PCs)                                | Kubernetes (this chart)                                                                                   |
|:------------------------------------------------------|:----------------------------------------------------------------------------------------------------------|
| Profiles `pc1` … `pc5`, services `-1` / `-2`          | No profiles. Each service is a Deployment with `replicas: 2`.                                             |
| `${IP_PCx}` in every address                          | Service DNS names (`postgresql`, `rabbitmq`, `keycloak`, `redis-aircraft-headless`, …).                   |
| `EUREKA_INSTANCE_IP_ADDRESS=${IP_PCx}`                | Pod IP, injected with the downward API (`status.podIP`).                                                  |
| Two ports per service (`8081`, `8082`)                | One port per service. Both replicas use the same port, in different pods.                                 |
| `api-gateway-1` (`7979`) and `api-gateway-2` (`7980`) | Two Deployments, `api-gateway` (`7979`) and `api-gateway-2` (`7980`), two replicas each.                  |
| HAProxy on PC1 (TCP mode, TLS pass-through)           | Traefik `IngressRouteTCP` with TLS pass-through (section 9.1).                                            |
| `.env` file                                           | `ConfigMap` objects (configuration) and `Secret` objects (passwords and client secrets).                  |
| Three Redis nodes per service                         | A three-node Redis Cluster per service (3 masters, no replicas), with a volume per node (section 7.4).    |
| Three independent RabbitMQ brokers                    | One RabbitMQ broker.                                                                                      |

---

## 2. Components and replicas

| Component                          | Kind        | Replicas                       | Port(s)              | Notes                                                                                                              |
|:-----------------------------------|:------------|:-------------------------------|:---------------------|:-------------------------------------------------------------------------------------------------------------------|
| `aircraft-service`                 | Deployment  | 2                              | `8081`, gRPC `10081` | PostgreSQL `aircraft_db`, Redis `redis-aircraft`                                                                   |
| `airport-service`                  | Deployment  | 2                              | `8091`               | PostgreSQL `airport_db`, Redis `redis-airport`                                                                     |
| `flight-service`                   | Deployment  | 2                              | `8111`               | PostgreSQL `flight_db`, Redis `redis-flight`                                                                       |
| `maintenance-service`              | Deployment  | 2                              | `8121`, gRPC `10121` | PostgreSQL `maintenance_db`, Redis `redis-maintenance`                                                             |
| `route-service`                    | Deployment  | 2                              | `8131`, gRPC `10131` | PostgreSQL `route_db`, Redis `redis-route`                                                                         |
| `api-gateway`                      | Deployment  | 2                              | `7979` (HTTPS)       | Validates the JWT and routes through Eureka (`lb://`)                                                              |
| `api-gateway-2`                    | Deployment  | 2                              | `7980` (HTTPS)       | Same image as `api-gateway`; second entry point                                                                    |
| `discovery-node1`                  | Deployment  | 1                              | `8761`               | Eureka node 1 (peer of node 2)                                                                                     |
| `discovery-node2`                  | Deployment  | 1                              | `8762`               | Eureka node 2 (peer of node 1)                                                                                     |
| `keycloak`                         | Deployment  | 1                              | `8180`               | Realm `aisafe`, imported at start                                                                                  |
| `postgresql`                       | StatefulSet | 1                              | `5432`               | Five databases created by `init.sql`; 1 Gi volume                                                                  |
| `rabbitmq`                         | Deployment  | 1                              | `5672`, `15672`      | Events for the CQRS projections                                                                                    |
| `redis-ha-<service>` (×5)          | StatefulSet | 3 each (full) / 1 each (local) | `6379`               | Redis primary-replica replication with Sentinel in the full environment; standalone Redis in the local environment |
| `redis-ha-<service>-sentinel` (×5) | StatefulSet | 3 each (full) / 1 each (local) | `26379`              | Sentinel monitors the Redis primary and manages automatic failover in the full environment                         |
| `prometheus`                       | Deployment  | 1                              | `9090`               | Scrapes pods through annotations                                                                                   |
| `grafana`                          | Deployment  | 1                              | `3000`               | Datasource `Prometheus` provisioned                                                                                |

The two Eureka nodes are the high-availability unit of the discovery service: they replicate each other's registry, exactly as `discovery-node1` and `discovery-node2` did on PC1 and PC3. PostgreSQL, Keycloak and RabbitMQ run with one replica; running them with several would need real replication, which is outside the scope of the local environment.

Callers use the Service name of a component (for example `aircraft-service:8081`) and Kubernetes spreads the connections over the ready pods. Service-to-service calls resolved through Eureka use the pod IP of each instance. Every gateway pod registers in Eureka under the name `APIGATEWAY`, so the full environment shows four instances of it (two Deployments with two replicas each).

---

## 3. Prerequisites

| Tool    | Used for                                            |
|:--------|:----------------------------------------------------|
| Docker  | Builds the images; runs the k3d cluster             |
| k3d     | Local Kubernetes cluster (k3s inside Docker)        |
| kubectl | Talks to the cluster                                |
| Helm 3  | Installs the chart                                  |
| JDK 21  | Builds the JARs (`./mvnw clean package -DskipTests`)|
| Node.js | Runs Newman (`npx newman`) for the Postman tests    |

Docker must be usable without `sudo` (the user must be in the `docker` group, and the session restarted after adding it). Check with `docker ps`.

Memory: with a single gateway the full environment needed almost 8 GB of RAM plus about 4 GB of swap (12 JVMs plus infrastructure and monitoring). The second gateway adds two JVMs, and the Redis Clusters add 15 small pods, so the full environment now needs more than that. Use the light variant (section 6) on smaller machines.

---

## 4. Repository layout

```
deploy/helm/sidis/
├── Chart.yaml
├── values.yaml            # full environment (2 replicas)
├── values-local.yaml      # light environment (1 replica, lower requests)
├── files/
│   └── realm-aisafe.json  # copy of keycloak/realm-aisafe.json
├── tests/                 # every deployment test (section 11)
│   ├── lib.sh             # shared helpers (checks, port-forwards, Keycloak token, Prometheus queries)
│   ├── smoke-test.sh      # Keycloak + gateway + roles
│   ├── test-replicas.sh   # replicas, Eureka registration, load distribution between pods
│   ├── test-ingress.sh    # the three Ingress entries and the balance between gateways
│   ├── test-resilience.sh # deletes a pod and checks the service keeps answering
│   ├── run-postman.sh     # Postman collection (Newman)
│   ├── run-java-tests.sh  # ./mvnw clean package verify against the cluster
│    ├── test-hpa.sh        # HPA test
│   └── run-all.sh         # runs the tests above and prints a summary
└── templates/
    ├── _helpers.tpl
    ├── config.yaml        # application-config + database-secret + application-secret
    ├── services.yaml      # the five services and the two gateways (ConfigMap, Deployment, Service)
    ├── discovery.yaml     # Eureka nodes
    ├── postgresql.yaml
    ├── redis.yaml         # Redis Clusters (StatefulSet, headless Service, init Job)
    ├── rabbitmq.yaml
    ├── keycloak.yaml
    ├── monitoring.yaml    # Prometheus and Grafana
    ├── ingress.yaml       # Traefik IngressRouteTCP (TLS pass-through)
    └── NOTES.txt
```

`files/realm-aisafe.json` must be kept in sync with `../keycloak/realm-aisafe.json` (a Helm chart can only read files inside its own directory). A `.helmignore` with the line `tests/` keeps the test scripts out of the packaged chart.

---

## 5. Build the images and create the cluster

```bash
# 1. Cluster (once). Port 8443 of the host reaches the Traefik entry point of the cluster.
k3d cluster create sidis-local --servers 1 --agents 2 \
  -p "8080:80@loadbalancer" -p "8443:443@loadbalancer"
kubectl config current-context        # k3d-sidis-local

# For a cluster that was created without the 8443 mapping:
k3d cluster edit sidis-local --port-add "8443:443@loadbalancer"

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

The cluster cannot see the local Docker images, so every image must be imported again after it is rebuilt (`k3d image import`), followed by `kubectl rollout restart deploy/<name>`. Both gateways use the same `api-gateway` image.

To use images from the GitHub Container Registry instead of local ones, set the registry: `--set image.registry=ghcr.io/<owner>` (names must be lowercase).

---

## 6. Install, upgrade and remove

```bash
# Full environment (2 replicas per service) - this is the reference deployment
helm install sidis deploy/helm/sidis -n sidis --create-namespace

# Light environment for daily development (1 replica)
helm upgrade sidis deploy/helm/sidis -n sidis -f deploy/helm/sidis/values-local.yaml

# Back to the full environment
helm upgrade sidis deploy/helm/sidis -n sidis

# Remove everything (the volumes are kept until deleted)
helm uninstall sidis -n sidis
kubectl -n sidis delete pvc --all
```
### Windows

```powershell
docker build -t sidis-tests deploy/helm/sidis/tests

docker run --rm -it --network k3d-sidis-local `
  --add-host keycloak:127.0.0.1 `
-v "${PWD}:/repo" `
  -v "$env:USERPROFILE\.kube\config:/tmp/kube-host:ro" `
-v sidis-m2:/root/.m2 `
  sidis-tests ./run-all.sh
# Flags can expand be appended in the run-all.sh
```

All pods start at the same time. An init container (`wait-for-dependencies`) holds each business service until Eureka and Keycloak answer (and PostgreSQL and RabbitMQ, for services with a database), so a full start takes about 3 to 5 minutes. The Redis Clusters are formed by one Helm hook Job per service, so `helm install` and `helm upgrade` take longer than the plain pod start. Check progress with `kubectl -n sidis get pods -w`.

When starting the full environment on a small machine, start in phases: `--set defaults.replicas=0` brings up only the infrastructure; raise it to `1` and then to `2` once the previous step is `1/1`. To save memory while keeping the other services at two replicas, run one replica of the second gateway: `--set services.api-gateway-2.replicas=1`.

---

## 7. Configuration

### 7.1. ConfigMaps

| ConfigMap             | Used by                                  | Content                                                                                                                                     |
|:----------------------|:-----------------------------------------|:--------------------------------------------------------------------------------------------------------------------------------------------|
| `application-config`  | every business service and both gateways | Spring profile `docker`, Eureka URLs, RabbitMQ address, Keycloak issuer URI, actuator probe settings, Eureka timings, Redis topology refresh |
| `<service>-config`    | the service itself                       | `SERVER_PORT`, `SPRING_DATASOURCE_URL`, `SPRING_REDIS_CLUSTER_NODES` (the three Redis nodes of the service)                                 |
| `keycloak-realm`      | Keycloak                                 | The `aisafe` realm, mounted in `/opt/keycloak/data/import`                                                                                  |
| `postgres-init`       | PostgreSQL                               | `init.sql` that creates the five databases (runs only on the first start of an empty volume)                                                |
| `prometheus-config`   | Prometheus                               | Scrape configuration                                                                                                                        |
| `grafana-datasources` | Grafana                                  | Provisioned `Prometheus` datasource                                                                                                         |

Each service loads `application-config` and its own `<service>-config` with `envFrom`, so Spring properties are overridden through environment variables, with no change to the application code.
 
### 7.2. Secrets

| Secret               | Content                                                                                                        |
|:---------------------|:---------------------------------------------------------------------------------------------------------------|
| `database-secret`    | PostgreSQL user and password (`SPRING_DATASOURCE_USERNAME`, `SPRING_DATASOURCE_PASSWORD`, `POSTGRES_PASSWORD`) |
| `application-secret` | The five Keycloak client secrets, the Keycloak admin account and the four seed user passwords                  |

The values in `values.yaml` are development defaults. Do not commit real secrets: override them with `--set secrets.application.<KEY>=...` or `-f values-secret.yaml` (kept outside the repository).

### 7.3. Eureka timing

To shorten the time a dead pod stays in the registry (pods change IP at every rollout), the chart sets: lease renewal `10 s`, lease expiration `30 s`, registry fetch `10 s`, load-balancer cache `5 s`; and, on the Eureka servers, self-preservation off and eviction every `5 s`. These are local-environment settings; the defaults of Eureka suit a production network better.

### 7.4. Redis Clusters

Each business service has its own Redis (`redis-aircraft`, `redis-airport`, `redis-flight`, `redis-maintenance`, `redis-route`). Each has 3 replicas and 3 Sentinels to provide high-availability.

### 7.5. Horizontal Pod Autoscaling (HPA)

The chart configures a Kubernetes Horizontal Pod Autoscaler (HPA) for `maintenance-service`. Instead of maintaining a fixed number of replicas, Kubernetes automatically adjusts the number of pods according to CPU utilization.

The HPA uses the `autoscaling/v2` API and targets the `maintenance-service` Deployment.

**Configuration**

| Setting | Value | Description |
|:--------|:------|:------------|
| Minimum replicas | `2` | The service always keeps at least two pods |
| Maximum replicas | `5` | The service never scales beyond five pods |
| Metric | CPU utilization | Scaling is based on average CPU usage |
| CPU target | `60%` | Target utilization relative to the CPU request |
| CPU request | `200m` | Used as the baseline for calculating utilization |
| CPU limit | `1000m` | Maximum CPU available to each pod |
| Memory request | `384Mi` | Guaranteed memory reservation |
| Memory limit | `768Mi` | Maximum memory available to each pod |

With a CPU request of `200m`, the 60% target corresponds to approximately `120m` of average CPU usage per pod.

**Scaling behaviour**

The HPA uses custom scaling policies to control how quickly the Deployment scales:

| Direction | Setting | Value |
|:----------|:--------|:------|
| Scale up | Stabilization window | `0` seconds |
| Scale up | Pods policy | Maximum 2 additional pods per 60 seconds |
| Scale up | Percentage policy | Maximum 100% increase per 60 seconds |
| Scale up | Policy selection | `Max` |
| Scale down | Stabilization window | `120` seconds |
| Scale down | Percentage policy | Maximum 50% reduction per 60 seconds |
| Scale down | Policy selection | `Max` |

The `Max` selection policy allows the HPA to use the policy that permits the largest scaling change. Scale-up has no stabilization delay, allowing the service to react quickly to increased CPU demand. Scale-down waits for a stable period of 120 seconds to avoid removing pods too quickly when CPU utilization temporarily decreases.

Only CPU is used as the scaling metric. Memory is deliberately not used because JVM heap memory can remain allocated even after application traffic decreases.

**Helm configuration**

Autoscaling is enabled for `maintenance-service` in `values.yaml`:

```yaml
services:
  maintenance-service:
    autoscaling:
      enabled: true
      minReplicas: 2
      maxReplicas: 5
      targetCPUUtilizationPercentage: 60
```

The HPA template creates an `autoscaling/v2` resource for every service with `autoscaling.enabled: true`. The values above are also the template defaults when individual settings are omitted.

When HPA is enabled, the Deployment template does not define a fixed `spec.replicas` value. The HPA controls the number of replicas.

**Metrics Server**

The cluster requires Metrics Server to provide CPU metrics to the HPA. Without available resource metrics, the autoscaler cannot calculate the desired number of replicas.

Check the metrics API:

```bash
kubectl top nodes
kubectl top pods -n sidis
```

Inspect the autoscaler:

```bash
kubectl get hpa -n sidis
kubectl describe hpa maintenance-service -n sidis
```

The `TARGETS` column should show the current CPU utilization compared with the configured target of `60%`.

**Validation**

The HPA was tested by generating CPU load inside the running `maintenance-service` pods and monitoring the number of replicas.

The test verified both scale-up and scale-down behaviour.

Observed result:

| Check | Expected | Observed |
|:------|:---------|:---------|
| Initial replicas | 2 | 2 |
| Scale-up | Up to 5 | 4, then 5 |
| Maximum replicas | 5 | 5 |
| Scale-down | Return to minimum | 2 |
| Minimum replicas | 2 | 2 |
| CPU target | 60% | 60% |
| Test checks passed | All | 14 |
| Test checks failed | 0 | 0 |

The test completed successfully:

```text
SuccessfulRescale New size: 4 reason CPU above target
SuccessfulRescale New size: 5 reason CPU above target
SuccessfulRescale New size: 2 reason All metrics below target

PASS 14
FAIL 0
WARN 0

initial: 2
peak: 5
final: 2
min: 2
max: 5
target: 60
```

This confirms that the HPA can scale the service up when CPU demand increases and return it to the configured minimum after the load disappears.

**Operational commands**

```bash
# List all HPAs
kubectl get hpa -n sidis

# Inspect maintenance-service autoscaling
kubectl describe hpa maintenance-service -n sidis

# Watch replica changes
kubectl get deployment maintenance-service -n sidis -w

# Monitor pod CPU usage
kubectl top pods -n sidis

# Watch HPA events
kubectl get events -n sidis --sort-by='.lastTimestamp'
```
### 7.6. Canary deployment (`flight-service`)

`flight-service` is released with a canary strategy: the new version runs next to the stable one, receives a growing share of the traffic, is validated, and is then promoted or rolled back.

**How it works**

The chart renders two Deployments for `flight-service`, behind the same Service:

| Deployment               | Label          | Image                                  | Replicas                |
|:-------------------------|:---------------|:---------------------------------------|:------------------------|
| `flight-service`         | `track=stable` | `flight-service:<services.flight-service.tag>` | `total - canary replicas` |
| `flight-service-canary`  | `track=canary` | `flight-service:<canary.flight-service.tag>`   | `canary.flight-service.replicas` |

The Service selects only `app: flight-service` (no `track`), so it routes to both versions. Every pod also registers in Eureka with its own IP, so the calls that go through Eureka (`lb://`) are spread over stable and canary pods too. The share of traffic received by the canary is therefore the share of pods it represents:

| Total pods | Canary pods | Canary traffic |
|:-----------|:------------|:---------------|
| 4 (full)   | 1           | 25%            |
| 4 (full)   | 2           | 50%            |
| 3 (local)  | 1           | 33%            |
| 3 (local)  | 2           | 66%            |

The granularity is `1 / total pods`; a 10% step would need ten pods. Total pods stay constant during the process: when the canary grows, the stable Deployment shrinks by the same amount.

**Helm configuration**

```yaml
services:
  flight-service:
    replicas: 4          # total pods (3 in values-local.yaml)
    tag: v1              # stable version (falls back to image.tag)

canary:
  flight-service:
    enabled: false       # true creates flight-service-canary
    tag: ""              # new version
    replicas: 1          # canary pods
```

Only the services listed under `canary:` get the `track` label and the second Deployment. The canary pods also receive the Micrometer tags `track` and `version`, so both versions can be compared in Prometheus and Grafana:

```text
sum by (track) (rate(http_server_requests_seconds_count{app="flight-service"}[1m]))
sum by (track) (rate(http_server_requests_seconds_count{app="flight-service",status=~"5.."}[1m]))
```

**Release procedure (`tests/test-canary.sh`)**

```bash
# images of both versions in the cluster
docker tag flight-service:latest flight-service:v2
k3d image import flight-service:v2 -c sidis-local

cd deploy/helm/sidis/tests
./test-canary.sh auto v2     # gradual canary with validation and automatic rollback
./test-canary.sh start v2    # or step by step:
./test-canary.sh step 2      #   increase the canary
./test-canary.sh promote     #   canary becomes the stable version
./test-canary.sh rollback    #   remove the canary
./test-canary.sh status
```

`auto` goes through every step in `CANARY_STEPS` (default `1 2`), and in each one it:

1. upgrades the release (`helm upgrade --wait`), which already depends on the startup and readiness probes;
2. waits `SOAK` seconds (60 by default) for Eureka to propagate the new instances;
3. validates the canary: no container restarts, `/actuator/health/readiness` answers `200` through a port-forward to a canary pod, the smoke paths (`SMOKE_PATHS`) answer `2xx`, `401` or `403`, and Eureka lists the expected number of `FLIGHT-SERVICE` instances.

If every step passes, the canary is **promoted**: the stable Deployment is upgraded to the new tag with a normal rolling update and the canary Deployment is removed. If the upgrade or a validation fails, the **rollback** runs automatically.

**Rollback**

The stable Deployment is never touched while the canary runs, so the rollback only removes the canary: it is scaled to 0 (immediate effect), the release is upgraded with `canary.flight-service.enabled=false` and the Deployment is deleted. Traffic goes back to the stable pods only. After a promotion, use `helm rollback sidis <revision>` to go back to the previous version.

**Parameters of the script**

| Variable        | Default                           | Meaning                                                      |
|:----------------|:----------------------------------|:-------------------------------------------------------------|
| `CANARY_TOTAL`  | `3`                               | Total `flight-service` pods (4 with `values.yaml`)           |
| `CANARY_STEPS`  | `1 2`                             | Canary pods in each step                                     |
| `SOAK`          | `60`                              | Seconds of observation per step                              |
| `HELM_TIMEOUT`  | `5m`                              | Timeout of each `helm upgrade --wait`                        |
| `VALUES_FILE`   | `values-local.yaml`               | Values file (empty = use only `values.yaml`)                 |
| `STABLE_TAG`    | `v1`                              | Tag expected before the test                                 |
| `NEW_TAG`       | `v2`                              | Tag released by the test                                     |
| `SMOKE_PATHS`   | `/actuator/health/liveness`       | Paths called on the canary pod                               |

For the full environment: `VALUES_FILE= CANARY_TOTAL=4 ./test-canary.sh`. With no argument, the script runs the complete test: a successful release (`STABLE_TAG` to `NEW_TAG`) and a failed one (non-existent image) that must end in rollback, and writes the output to `canary-results-<date>.txt`.

**Validation**

| Check                         | Expected                          | Observed                     |
|:------------------------------|:----------------------------------|:-----------------------------|
| Canary at 25% and at 50%      | Readiness `200`, 0 restarts       | OK in both steps             |
| Eureka instances              | 4 (stable + canary)               | 4                            |
| Promotion                     | Stable tag is the new one         | `v1` to `v2`, 4 pods ready   |
| Canary after promotion        | Removed                           | Removed                      |
| Failed release (bad image)    | Refused, automatic rollback       | Refused after the timeout    |
| Stable after the failure      | Unchanged, 4 pods ready           | `v2`, 4 pods ready           |

**Notes**

- **First installation.** The selector of a Deployment is immutable. The first time the chart is applied over an older release, `flight-service` gains the `track: stable` label and the upgrade fails with `field is immutable`. Delete the Deployment once (`kubectl -n sidis delete deploy flight-service`) and upgrade again.
- **Images.** Both tags must exist in the cluster (`k3d image import`), otherwise the pods stay in `ImagePullBackOff`. With `image.registry` set, the tags must exist in the registry.
- **Persisting a promotion.** The script sets the tag with `--set`. After a promotion, update `services.flight-service.tag` in `values.yaml`, otherwise the next plain `helm upgrade` goes back to the old tag.
- **Failed upgrades.** Helm compares a new upgrade with the last *successful* revision, so a canary created by a failed upgrade is not removed by the next one. The rollback deletes the canary Deployment explicitly for that reason.
- **Compatibility.** During the process both versions serve requests at the same time (and a client may hit either one), so a new version must stay compatible with the messages and contracts of the stable one.
---

## 8. Probes, resources and health

| Probe       | Endpoint                     | Behaviour                                                           |
|:------------|:-----------------------------|:--------------------------------------------------------------------|
| `startup`   | `/actuator/health/liveness`  | Checked every 5 s, tolerates up to 6 minutes (JVM start under load) |
| `liveness`  | `/actuator/health/liveness`  | Restarts the container if it stops answering                        |
| `readiness` | `/actuator/health/readiness` | Removes the pod from the Service until it is ready                  |

The gateways serve HTTPS, so their probes use `scheme: HTTPS`. The infrastructure uses native probes: `pg_isready` (PostgreSQL), `redis-cli ping` and `cluster info` (Redis), `rabbitmq-diagnostics` (RabbitMQ), Keycloak's management port `9000` (`/health/started`, `/health/live`, `/health/ready`), and the health endpoints of Prometheus and Grafana.

Every container has CPU and memory `requests` and `limits` (`defaults.resources` for the business services and gateways: request `150m` / `256Mi`, limit `1000m` / `512Mi`). The JVM runs with `-Xmx256m` (from the Dockerfile), `-XX:TieredStopAtLevel=1` and `-XX:+UseSerialGC` (from `JAVA_TOOL_OPTIONS`) to start faster and use less memory.

---

## 9. Access from the host

### 9.1. Ingress (the two gateways)

The two gateways are reached through Traefik, the ingress controller that k3s installs. `templates/ingress.yaml` creates a Traefik `IngressRouteTCP` on the `websecure` entry point with **TLS pass-through**: Traefik forwards the encrypted connection to the gateway without decrypting it, so TLS still ends at the gateway (self-signed certificate `sidis-keystore.p12`). This is the same design as HAProxy in TCP mode on the five PCs.

| Entry                                     | Host (TLS server name)   | Target                      |
|:------------------------------------------|:-------------------------|:----------------------------|
| Gateway 1                                 | `gateway1.localhost`     | `api-gateway:7979`          |
| Gateway 2                                 | `gateway2.localhost`     | `api-gateway-2:7980`        |
| Balanced entry (any other name or IP)     | `localhost`, `127.0.0.1` | Both gateways, equal weight |

The cluster maps port `8443` of the host to port `443` of Traefik (section 5):

```bash
curl -k https://localhost:8443/api/hangar/aircraft                 # balanced
curl -k https://gateway1.localhost:8443/api/hangar/aircraft        # gateway 1
curl -k https://gateway2.localhost:8443/api/hangar/aircraft        # gateway 2
# if a name does not resolve on the host:
curl -k --resolve gateway1.localhost:8443:127.0.0.1 https://gateway1.localhost:8443/...
```

Requests need a token from Keycloak like any other call (`401` without one). The hostnames are set in `ingress.hosts` in `values.yaml`; `ingress.enabled: false` removes the Ingress. The `IngressRouteTCP` is a Traefik resource (`ingress.apiVersion`, default `traefik.io/v1alpha1`); a standard Kubernetes `Ingress` cannot pass TLS through to the backend.

### 9.2. Port-forward (everything else)

Only the gateways are published. Use `kubectl port-forward` for the rest (it blocks the terminal; open one per terminal or send it to the background with `&`):

| What               | Command                                                        | URL                                          |
|:-------------------|:---------------------------------------------------------------|:---------------------------------------------|
| Keycloak           | `kubectl -n sidis port-forward svc/keycloak 8180:8180`         | `http://localhost:8180`                      |
| Eureka             | `kubectl -n sidis port-forward svc/discovery-node1 8761:8761`  | `http://localhost:8761`                      |
| Prometheus         | `kubectl -n sidis port-forward svc/prometheus 9090:9090`       | `http://localhost:9090/targets`              |
| Grafana            | `kubectl -n sidis port-forward svc/grafana 3000:3000`          | `http://localhost:3000` (admin / see values) |
| A gateway directly | `kubectl -n sidis port-forward svc/api-gateway 7979:7979`      | `https://localhost:7979` (self-signed)       |

Keycloak's hostname is fixed to `http://keycloak:8180`, so every token has the issuer `http://keycloak:8180/realms/aisafe`, which is also what the services expect. To use the Keycloak admin console in a browser, add `127.0.0.1 keycloak` to `/etc/hosts`. Token requests with `curl` against `localhost:8180` work without it.

Stop all port-forwards with `pkill -f "kubectl.*port-forward"`.

---

## 10. Observability

Prometheus scrapes each pod of the business services and of both gateways (annotations `prometheus.io/scrape`, `path`, `port`, `scheme`) and the two Eureka nodes. In `http://localhost:9090/targets` every target must be `UP`. In Grafana, the `Prometheus` datasource is ready; importing dashboard `4701` (JVM Micrometer) gives a JVM overview. Useful queries:

| Query                                                                       | Shows                        |
|:----------------------------------------------------------------------------|:-----------------------------|
| `up`                                                                        | Scrape status of each target |
| `jvm_memory_used_bytes{area="heap"}`                                        | Heap per pod                 |
| `process_cpu_usage`                                                         | CPU per JVM                  |
| `sum by (pod) (http_server_requests_seconds_count{app="aircraft-service"})` | Requests handled per pod     |

The request counters are cumulative since the pod started, so compare two readings (before and after) to see how much traffic a test produced. The scripts in `tests/` do this.

---

## 11. Tests

Every deployment test is a script in `helm/sidis/tests`. They share `lib.sh` (the checks, the port-forwards, the Keycloak token and the Prometheus queries) and run from any directory. Each one prints `OK` or `FALHA` per check and exits with a non-zero code when a check fails. They use the development values of `values.yaml`; set `AISAFE_*_PASSWORD` or `*_CLIENT_SECRET` in the environment if the values were changed.

| Script               | What it proves                                                                                                                                          | Expected result                                                  |
|:---------------------|:--------------------------------------------------------------------------------------------------------------------------------------------------------|:-----------------------------------------------------------------|
| `smoke-test.sh`      | Keycloak answers, the `planner` token is issued, the gateway returns `401` without a token, `200` with it and `403` on an `ADMIN`/`AUDITOR` endpoint    | Chain Keycloak → gateway → Eureka → service → PostgreSQL / Redis |
| `test-replicas.sh`   | Every service and both gateways have the expected ready replicas, Eureka lists the expected instances, and requests reach every `aircraft-service` pod  | `2/2` replicas; both pods receive requests                       |
| `test-ingress.sh`    | The three Ingress entries answer on port `8443` (`401` without token, `200` with it) and the balanced entry reaches both gateways                       | Both gateways receive at least 10 of the 30 requests             |
| `test-resilience.sh` | Deletes one `aircraft-service` pod; the service keeps answering through the other, the last 10 requests are `200` and the Deployment returns to 2 ready | Short window of errors, then only `200`                          |
| `run-postman.sh`     | The Postman collection of the CI pipeline passes against the cluster (Newman)                                                                           | Newman exit code `0`                                             |
| `run-java-tests.sh`  | The Java tests pass against the cluster (section 11.2)                                                                                                  | Maven `BUILD SUCCESS`                                            |
| `run-all.sh`         | Runs the scripts above in sequence and prints a summary                                                                                                 | Every script `OK`                                                |
| `test-hpa.sh`        | Generates CPU load and verifies automatic scale-up and scale-down of `maintenance-service`                                                              | Scales from 2 to 5 replicas and returns to 2; all checks pass    |
### 11.1. Running them

```bash
./deploy/helm/sidis/tests/run-all.sh                          # smoke-test, test-replicas, test-ingress
./deploy/helm/sidis/tests/run-all.sh --resilience --postman   # plus the pod deletion and the Postman collection
./deploy/helm/sidis/tests/test-ingress.sh                     # one test alone

# Light environment (values-local.yaml, 1 replica per service):
EXPECTED_REPLICAS=1 ./deploy/helm/sidis/tests/run-all.sh
```

Notes:

- **Gateway `503` after a rollout.** For up to two minutes after pods are replaced, the gateway can still hold the IP of a pod that no longer exists (Eureka cache). If a check fails with `500` or `503` right after an upgrade, wait and run it again.
- **Load balance.** `test-replicas.sh` and `test-ingress.sh` measure the increase of the Prometheus counters during the test, and wait for the 15-second scrape (`SCRAPE_WAIT`, 20 s by default). Each takes about a minute.
- **Resilience.** During the 60 seconds of `test-resilience.sh`, some requests can fail (`500` or `503`) until the gateway refreshes its cache (about 10 seconds with the settings of section 7.3). The test accepts that window.
- **Postman data.** The collection creates data, so a second run against the same databases can fail on duplicates. To start from empty databases:

  ```bash
  helm uninstall sidis -n sidis
  kubectl -n sidis delete pvc --all
  helm install sidis deploy/helm/sidis -n sidis
  ```

### 11.2. Java tests

The CI pipeline runs `./mvnw verify` against processes started on the runner (Spring profile `test`, everything on `localhost`). `run-java-tests.sh` reproduces that layout with the cluster: it forwards to `localhost` the ports the tests expect (both gateways `7979` and `7980`, Keycloak `8180`, both Eureka nodes `8761` and `8762`, the five services and their gRPC ports), exports the seed passwords and client secrets, and runs `./mvnw -fae clean package verify` (`--fail-at-end`, so a module with failures does not stop the others). At the end it lists the test classes with failures or errors.

```bash
./deploy/helm/sidis/tests/run-java-tests.sh          # mode http (default): only the *HttpTest classes
./deploy/helm/sidis/tests/run-java-tests.sh all      # every test
```

| Mode   | Runs                                                       | Needs                                                           |
|:-------|:-----------------------------------------------------------|:----------------------------------------------------------------|
| `http` | The end-to-end tests that call the gateways (`*HttpTest`)  | The cluster, everything `1/1`                                   |
| `all`  | Every test, including the repository tests (`@DataJpaTest`) | The cluster plus PostgreSQL and RabbitMQ forwarded to localhost |

Limits to keep in mind:

- The repository tests of each module use PostgreSQL on `localhost`. Pointed at the live databases of the cluster, they mix test data with the data of the environment; they are meant to run against empty databases, as the CI pipeline does.
- The Redis Clusters are not forwarded. Tests that start their own Spring context with the `test` profile use a standalone Redis client on `localhost`, which does not work against a cluster with several masters (`MOVED` redirections). To run them locally, install the chart with `--set redis.nodes=1` and forward the Redis ports.
- The tokens issued by the cluster's Keycloak have the issuer `http://keycloak:8180/realms/aisafe`. Add `127.0.0.1 keycloak` to `/etc/hosts` so that tests that validate the issuer find the same name.
- `clean` deletes the JARs, and a failed run does not rebuild them. Before building the images again, run `./mvnw clean package -DskipTests`.

---

## 12. Troubleshooting

| Symptom                                                | Cause and fix                                                                                                                                                                              |
|:-------------------------------------------------------|:-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `permission denied ... docker.sock`                    | The user is not in the `docker` group of the current session. Log out and in, or use `newgrp docker`.                                                                                      |
| `ErrImagePull` / `ImagePullBackOff`                    | The image was not imported. Run `k3d image import <image>:latest -c sidis-local` (also for `busybox:1.36`).                                                                                |
| Pods stay in `Init:0/1`                                | A dependency (Eureka, Keycloak, PostgreSQL or RabbitMQ) is not ready. `kubectl -n sidis logs <pod> -c wait-for-dependencies` names it.                                                     |
| `CrashLoopBackOff` right after install                 | Services started before their dependencies. Wait for the init containers; check `kubectl -n sidis logs <pod> --previous`.                                                                  |
| Startup probe `404`                                    | The service has no `spring-boot-starter-actuator`, or the health probes are not enabled.                                                                                                   |
| `500 Unable to connect to Redis`                       | The Redis Cluster is not formed. Check `kubectl -n sidis exec redis-aircraft-0 -- redis-cli cluster info` (`cluster_state:ok`, `cluster_known_nodes:3`) and `kubectl -n sidis logs job/redis-aircraft-cluster-init`. |
| A Redis pod in `CrashLoopBackOff`                      | `kubectl -n sidis logs redis-aircraft-0`. If the cluster was formed with another `redis.nodes`, delete the StatefulSets and volumes (section 7.4).                                          |
| `500` / `503` for 1 to 2 minutes after a rollout       | The gateway still holds the IP of a pod that no longer exists (Eureka cache). Wait, then retry.                                                                                            |
| `409 Airport does not exist` when creating a route     | `route-service` cannot see the airport: check `kubectl -n sidis logs deploy/route-service` and `deploy/airport-service`, and whether the RabbitMQ projection into Redis is up to date.     |
| `no matches for kind "IngressRouteTCP"`                | Traefik is missing or uses another API group. `kubectl get crd \| grep -i traefik`; set `--set ingress.apiVersion=<group>/v1alpha1` or `--set ingress.enabled=false`.                      |
| `connection refused` on `https://localhost:8443`       | The port is not mapped. `k3d cluster edit sidis-local --port-add "8443:443@loadbalancer"`; check `kubectl -n kube-system get svc traefik`.                                                 |
| Ingress answers with an empty reply                    | The TLS server name matches no route (use `gateway1.localhost`, `gateway2.localhost` or any other name for the balanced entry), or the gateways are not ready.                             |
| `database "x_db" does not exist`                       | `init.sql` only runs on an empty volume. Delete the PVC and the pod (`kubectl -n sidis delete pvc --all`).                                                                                  |
| Pods `OOMKilled` or the machine swaps heavily          | Not enough memory. Use `values-local.yaml` (1 replica) or increase the swap.                                                                                                               |
| `address already in use` on a port-forward             | An old port-forward is still running: `pkill -f "kubectl.*port-forward"`.                                                                                                                  |

---

## 13. Known limitations

- **Ingress.** Only the gateways are published, through Traefik with TLS pass-through on host port `8443`. The other components (Keycloak, Eureka, Prometheus, Grafana) are reached with `kubectl port-forward`. The gateways keep their own TLS with a self-signed certificate.
- **Redis.** Each Redis Cluster has three masters and no replicas: if a node is down, the slots it owns are unavailable until the pod returns (its data is kept on its volume). Changing `redis.nodes` on an existing release needs the StatefulSets and volumes to be deleted first.
- **RabbitMQ.** One broker, no clustering, no persistent volume.
- **PostgreSQL.** One instance with a 1 Gi volume and no replication.
- **Keycloak.** Dev mode, embedded store, HTTP. The realm is re-imported at every start, and changes made in the admin console are lost on restart.
- **Eureka.** Two nodes with self-preservation disabled and short leases, which is convenient locally but not suited to an unreliable network.
- **Secrets.** `values.yaml` holds development values. Real secrets must be supplied at install time and never committed.
- **Failure window.** After a pod is lost or replaced, requests routed to its old IP can fail for a few seconds (section 11.1). Removing that window would need retries in the gateway.
- **Java tests.** The repository tests are not meant to run against the live databases of the cluster, and the Redis Clusters are not reachable from outside (section 11.2).
- **Single node host.** The k3d cluster runs on one machine, so node-level failures are not covered by the replicas.

---

## 14. CI/CD

The existing `ci.yml` and `cd.yml` workflows are unchanged: CI compiles and runs the end-to-end and Postman tests on the runner, and CD publishes the images to GHCR. Deploying to a cluster reachable from the runner (or a CI job that creates a throw-away k3d cluster, runs `helm install --wait` and then `tests/run-all.sh`) is a possible next step.
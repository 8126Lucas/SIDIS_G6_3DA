# Kubernetes Deployment (k3d + Helm)

This document describes how the AISafe Flight Management System (SIDIS) runs on a local Kubernetes cluster. It replaces the five-PC `../../docker-compose.yml` layout described in [global-network-and-ports.md](../../docs/global-network-and-ports.md) for local execution: the whole system runs on one machine, and the Kubernetes scheduler decides where each pod runs.

The deployment is a single Helm chart in `../helm/sidis`. Installing it creates every component below, so the environment is reproducible with a few commands.

---

## 1. What changed compared to docker-compose

| docker-compose (5 PCs)                       | Kubernetes (this chart)                                                                                                     |
|:---------------------------------------------|:----------------------------------------------------------------------------------------------------------------------------|
| Profiles `pc1` … `pc5`, services `-1` / `-2` | No profiles. Each service is a Deployment with `replicas: 2` (`flight-service`: 4; `maintenance-service` and `api-gateway`: HPA). |
| `${IP_PCx}` in every address                 | Service DNS names (`postgresql`, `rabbitmq`, `keycloak`, `redis-ha-aircraft-sentinel`, …).                                  |
| `EUREKA_INSTANCE_IP_ADDRESS=${IP_PCx}`       | Pod IP in the Eureka instance id (downward API, `status.podIP`); the hostname is the Service name (section 7.3).            |
| Two ports per service (`8081`, `8082`)       | One port per service. All replicas use the same port, in different pods.                                                    |
| `api-gateway-1` and `api-gateway-2`          | One Deployment, `api-gateway` (`7979`), with at least two replicas managed by an HPA.                                       |
| HAProxy on PC1 (TCP mode, TLS pass-through)  | Traefik `IngressRouteTCP` with TLS pass-through (section 9.1).                                                              |
| `.env` file and certificate files            | `ConfigMap` objects (configuration) and `Secret` objects (passwords, client secrets and PKI), created by a script.          |
| Three Redis nodes per service (Redis Cluster) | Per service: one Redis primary, two replicas and three Sentinels; the services connect through Sentinel, not Cluster (section 7.4). |
| Three independent RabbitMQ brokers           | One RabbitMQ broker, with TLS (AMQPS).                                                                                      |
| mTLS between services                        | Spring profile `docker, mtls`; each pod mounts a keystore and truststore from a Secret in `/pki`.                           |

---

## 2. Components and replicas

| Component                          | Kind        | Replicas                       | Port(s)                | Notes                                                                                                                                                                              |
|:-----------------------------------|:------------|:-------------------------------|:-----------------------|:-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `aircraft-service`                 | Deployment  | 2                              | `8081`, gRPC `10081`   | PostgreSQL `aircraft_db`, Redis `redis-ha-aircraft`                                                                                                                                |
| `airport-service`                  | Deployment  | 2                              | `8091`                 | PostgreSQL `airport_db`, Redis `redis-ha-airport`                                                                                                                                  |
| `flight-service`                   | Deployment  | 4 (3 local)                    | `8111`                 | PostgreSQL `flight_db`, Redis `redis-ha-flight`; stable + canary Deployments (section 7.6)                                                                                         |
| `maintenance-service`              | Deployment  | 2 to 5 (HPA)                   | `8121`                 | PostgreSQL `maintenance_db`, Redis `redis-ha-maintenance`; autoscaled (section 7.5)                                                                                                |
| `route-service`                    | Deployment  | 2                              | `8131`, gRPC `10131`   | PostgreSQL `route_db`, Redis `redis-ha-route`                                                                                                                                     |
| `api-gateway`                      | Deployment  | 2 to 5 (HPA)                   | `7979` (HTTPS)         | Validates the JWT and routes through Eureka (`lb://`); autoscaled (section 7.5)                                                                                                    |
| `discovery-node1`                  | Deployment  | 1                              | `8761`                 | Eureka node 1 (peer of node 2)                                                                                                                                                    |
| `discovery-node2`                  | Deployment  | 1                              | `8762`                 | Eureka node 2 (peer of node 1)                                                                                                                                                    |
| `keycloak`                         | Deployment  | 1                              | `8180`, mgmt `9000`    | Realm `aisafe`, imported at start                                                                                                                                                 |
| `postgresql`                       | StatefulSet | 1                              | `5432`                 | Five databases created by `init.sql`; 1 Gi volume                                                                                                                                 |
| `rabbitmq`                         | Deployment  | 1                              | `5671`, `15672`, `15691` | AMQPS; events for the CQRS projections; metrics over HTTPS with mTLS (`15691`, #61)                                                                                                                                             |
| `redis-ha-<service>` (×5)          | StatefulSet | 3 each (full) / 1 each (local) | `6379`                 | One primary and two replicas (full environment); standalone Redis (local environment)                                                                                             |
| `redis-ha-<service>-sentinel` (×5) | StatefulSet | 3 each (full) / 1 each (local) | `26379`                | Sentinel monitors the primary and performs automatic failover                                                                                                                      |
| `prometheus`                       | Deployment  | 1                              | `9090` (HTTPS)         | Scrapes pods through annotations and RabbitMQ (`rabbitmq:15691`) over HTTPS with a client certificate; evaluates the alert rules of `prometheus-rules`; web endpoint also served over HTTPS (`web.yml`)                                                            |
| `grafana`                          | Deployment  | 1                              | `3000` (HTTPS)         | Dashboards of `files/dashboards/` (folder SIDIS); Prometheus (`https://prometheus:9090`), Loki (`http://loki:3100`) and Jaeger (`http://jaeger:16686`) datasources provisioned from a ConfigMap; credentials from `grafana-secret`; certificate from `grafana-pki` |
| `jaeger`                           | Deployment  | 1                              | `4317`, `4318`, `16686` | Receives service and gateway spans (OTLP); UI on `16686`; in-memory storage (section 10.2)                                                                                        |
| `loki`                             | StatefulSet | 1                              | `3100`                 | Receives service and gateway logs (OTLP); 2 Gi volume, 7-day retention (section 10.2)                                                                                              |

The two Eureka nodes are the high-availability unit of the discovery service: they replicate each other's registry, exactly as `discovery-node1` and `discovery-node2` did on PC1 and PC3. PostgreSQL, Keycloak and RabbitMQ run with one replica; running them with several would need real replication, which is outside the scope of the local environment.

Callers use the Service name of a component (for example `aircraft-service:8081`) and Kubernetes spreads the connections over the ready pods. Services registered in Eureka are also reached through their Service name (section 7.3). The gateway registers in Eureka under the name `APIGATEWAY`, with one instance per pod.

---

## 3. Prerequisites

| Tool    | Used for                                             |
|:--------|:-----------------------------------------------------|
| Docker  | Builds the images; runs the k3d cluster              |
| k3d     | Local Kubernetes cluster (k3s inside Docker)         |
| kubectl | Talks to the cluster                                 |
| Helm 3  | Installs the chart                                   |
| JDK 21  | Builds the JARs (`./mvnw clean package -DskipTests`) |
| Node.js | Runs Newman (`npx newman`) for the Postman tests     |

Docker must be usable without `sudo` (the user must be in the `docker` group, and the session restarted after adding it). Check with `docker ps`.

Memory: the full environment runs 14 application pods (4 of them `flight-service`), two Eureka nodes, Keycloak, RabbitMQ, PostgreSQL, Prometheus, Grafana, Jaeger, Loki and 30 small Redis and Sentinel pods. Expect to need more than 8 GB of RAM plus swap. Use the light variant (section 6) on smaller machines.

---

## 4. Repository layout

```
deploy/
├── README.md
├── docs/
│   └── deployment.md
└── helm/sidis/
    ├── Chart.yaml
    ├── values.yaml            # full environment (2 replicas)
    ├── values-local.yaml      # light environment (1 replica, lower requests)
    ├── files/
    │   ├── 20-tls.conf        # copy of rabbitmq/20-tls.conf
    │   ├── alerts/            # Prometheus alert rules + promtool tests (#61), also mounted by docker-compose
    │   ├── dashboards/        # Grafana dashboards (#61), also mounted by docker-compose
    │   ├── jaeger-config.yaml # copy of jaeger/jaeger-config.yaml
    │   ├── loki-config.yaml   # copy of loki/loki-config.yaml
    │   └── realm-aisafe.json  # copy of keycloak/realm-aisafe.json
    ├── scripts/
    │   └── create-secrets.sh  # creates the Secrets (credentials and PKI)
    ├── tests/                 # every deployment test (section 11)
    │   ├── lib.sh                 # shared helpers (checks, port-forwards, Keycloak token, Prometheus queries)
    │   ├── smoke-test.sh          # Keycloak + gateway + roles
    │   ├── test-replicas.sh       # replicas, Eureka registration, load distribution between pods
    │   ├── test-ingress.sh        # Ingress entry and the balance between gateway replicas
    │   ├── test-resilience.sh     # deletes a pod and checks the service keeps answering
    │   ├── test-redis-sentinel.sh # Sentinel state, service configuration, app connections and a real Redis failover
    │   ├── test-hpa.sh            # CPU load, scale-up and scale-down of maintenance-service
    │   ├── test-rolling-update.sh # rolling update of maintenance-service with the HPA active
    │   ├── test-canary.sh         # canary release of flight-service
    │   ├── reset-data.sh          # recreates the databases and Redis data
    │   ├── run-postman.sh         # Postman collection (Newman)
    │   ├── run-java-tests.sh      # ./mvnw clean package verify against the cluster
    │   ├── run-all.sh             # runs the tests above and prints a summary
    │   ├── run-in-container.sh    # runs any of them inside a container in the k3d network
    │   ├── container-entrypoint.sh
    │   └── Dockerfile
    └── templates/
        ├── _helpers.tpl
        ├── config.yaml         # application-config
        ├── services.yaml       # the five services and the gateway (ConfigMap, Deployment(s), Service)
        ├── hpa.yaml            # HorizontalPodAutoscalers
        ├── discovery.yaml      # Eureka nodes
        ├── postgresql.yaml
        ├── redis.yaml          # Redis StatefulSets (primary + replicas)
        ├── redis-sentinel.yaml # Sentinel StatefulSets
        ├── rabbitmq.yaml
        ├── keycloak.yaml
        ├── monitoring.yaml     # Prometheus, Grafana and their RBAC / datasources / dashboards / alert rules
        ├── tracing.yaml        # Jaeger (Deployment + Service)
        ├── logging.yaml        # Loki (ConfigMap, StatefulSet, Service)
        ├── ingress.yaml        # Traefik IngressRouteTCP (TLS pass-through)
        └── NOTES.txt
```

The `files/realm-aisafe.json`, `files/20-tls.conf`, `files/loki-config.yaml` and `files/jaeger-config.yaml` must be kept in sync with [keycloak/realm-aisafe.json](../../keycloak/realm-aisafe.json), [rabbitmq/20-tls.conf](../../rabbitmq/20-tls.conf), [loki/loki-config.yaml](../../loki/loki-config.yaml) and [jaeger/jaeger-config.yaml](../../jaeger/jaeger-config.yaml) (a Helm chart can only read files inside its own directory). The Loki, Jaeger and RabbitMQ pods carry a `checksum/config` annotation, so a change to their file restarts them on the next `helm upgrade`. `files/dashboards/` and `files/alerts/` have no copy: `docker-compose.yml` mounts them from the chart. Prometheus restarts when its configuration or the rules change (`checksum/config`, `checksum/rules`) and Grafana when a dashboard changes (`checksum/dashboards`). A `.helmignore` with the line `tests/` keeps the test scripts out of the packaged chart.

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
docker build -t apigateway:latest ./APIgateway && k3d image import apigateway:latest -c sidis-local

# 4. Tag used by the canary release of flight-service (the stable tag is latest in values.yaml)
docker tag flight-service:latest flight-service:v2
k3d image import flight-service:v2 -c sidis-local

# 5. Init container image used to wait for dependencies
docker pull busybox:1.36 && k3d image import busybox:1.36 -c sidis-local
```

The cluster cannot see the local Docker images, so every image must be imported again after it is rebuilt (`k3d image import`), followed by `kubectl rollout restart deploy/<name>`.

To use images from the GitHub Container Registry instead of local ones, set the registry: `--set image.registry=ghcr.io/<owner>` (names must be lowercase).

---

## 6. Install, upgrade and remove

```bash
# Generate the certificates
bash pki/generate-certs.sh

# Create the Secrets (credentials and PKI)
bash deploy/helm/sidis/scripts/create-secrets.sh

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

Note that `helm upgrade` without `-f values-local.yaml` and without `--reuse-values` always goes back to `values.yaml`.

All pods start at the same time. An init container (`wait-for-dependencies`) holds each service until Eureka and Keycloak answer (and PostgreSQL and RabbitMQ, for services with a database), so a full start takes about 3 to 5 minutes. Check progress with `kubectl -n sidis get pods -w`.

When starting the full environment on a small machine, start in phases: `--set defaults.replicas=0` brings up only the infrastructure and the services without an HPA; raise it to `1` and then to `2` once the previous step is `1/1`. The Deployments with an HPA (`maintenance-service`, `api-gateway`) have no fixed `replicas` and always follow the HPA minimum.

The Redis and Sentinel volumes survive `helm uninstall` and keep their state between installs (section 7.4). After removing a release, or after restarting the whole cluster (`k3d cluster stop` / `start`, which changes every pod IP), delete the PVCs of the Redis and Sentinel StatefulSets as well if the Sentinels report an address that does not belong to any pod.

### Running the tests from a container

The tests can run inside a container attached to the k3d network, which needs no local setup beyond Docker. `run-in-container.sh` builds the image, generates a kubeconfig that points to the k3d load balancer and mounts the repository:

```bash
# Linux / macOS
./deploy/helm/sidis/tests/run-in-container.sh                      # run-all.sh
./deploy/helm/sidis/tests/run-in-container.sh ./run-all.sh --resilience
./deploy/helm/sidis/tests/run-in-container.sh ./reset-data.sh -y
./deploy/helm/sidis/tests/run-in-container.sh ./test-redis-sentinel.sh
```

```powershell
# Windows (PowerShell)
docker build -t sidis-tests deploy/helm/sidis/tests

docker run --rm -it --network k3d-sidis-local `
  --add-host keycloak:127.0.0.1 `
  -v "${PWD}:/repo" `
  -v "$env:USERPROFILE\.kube\config:/tmp/kube-host:ro" `
  -v sidis-m2:/root/.m2 `
  sidis-tests ./run-all.sh
# Flags can be appended after run-all.sh
```

---

## 7. Configuration

### 7.1. ConfigMaps

| ConfigMap             | Used by                                   | Content                                                                                                                                                                                                      |
|:----------------------|:------------------------------------------|:-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `application-config`  | every business service and the gateway    | Spring profiles `docker, mtls`, Eureka URLs, RabbitMQ address (`rabbitmq:5671`), Keycloak issuer URI, actuator probe settings, Eureka and load balancer timings, `OTLP_TRACING_ENDPOINT` (`http://jaeger:4318/v1/traces`), `OTLP_LOGGING_ENDPOINT` (`http://loki:3100/otlp/v1/logs`), `LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs` (JSON console logs) |
| `<service>-config`    | the service itself                        | `SERVER_PORT`, `SPRING_DATASOURCE_URL`, `SPRING_DATA_REDIS_SENTINEL_MASTER`, `SPRING_DATA_REDIS_SENTINEL_NODES`                                                                                              |
| `keycloak-realm`      | Keycloak                                  | The `aisafe` realm, mounted in `/opt/keycloak/data/import`                                                                                                                                                   |
| `postgres-init`       | PostgreSQL                                | `init.sql` that creates the five databases (runs only on the first start of an empty volume)                                                                                                                 |
| `rabbitmq-tls-conf`   | RabbitMQ                                  | `20-tls.conf`, mounted in `/etc/rabbitmq/conf.d`                                                                                                                                                             |
| `prometheus-config`   | Prometheus                                | Scrape configuration (one job per service, the Eureka nodes and two RabbitMQ jobs), `rule_files`, rule evaluation every 15 s, and `web.yml` (TLS server configuration)                                                                                                    |
| `grafana-datasources` | Grafana                                   | `datasources.yaml`, mounted in `/etc/grafana/provisioning/datasources`: Prometheus (`https://prometheus:9090`) as the default datasource, Loki (`http://loki:3100`) and Jaeger (`http://jaeger:16686`), linked by `trace_id` |
| `prometheus-rules`    | Prometheus                                | `sidis.rules.yml` (from `files/alerts/`), mounted in `/etc/prometheus/rules` |
| `grafana-dashboard-provider` | Grafana                            | File provider for the folder SIDIS, mounted in `/etc/grafana/provisioning/dashboards` |
| `grafana-dashboards`  | Grafana                                   | The JSON files of `files/dashboards/`, mounted in `/var/lib/grafana/dashboards` |
| `loki-config`         | Loki                                      | `loki-config.yaml` (from `files/`): single binary, OTLP ingestion, `retention_period: 168h`                                                                                                                  |
| `jaeger-config`       | Jaeger                                    | `config.yaml` (from `files/jaeger-config.yaml`): OTLP receivers, in-memory storage with `max_traces: 5000`, query UI                                                                                         |

Each service loads `application-config` and its own `<service>-config` with `envFrom`, so Spring properties are overridden through environment variables, with no change to the application code. The pod template carries a `checksum/config` annotation, so a change in `application-config` restarts the pods on the next `helm upgrade`.

### 7.2. Secrets

The Secrets are created by `scripts/create-secrets.sh` before the chart is installed. They are not part of the chart or of `values.yaml`, so no password is committed.

| Secret                               | Content                                                                                       |
|:-------------------------------------|:----------------------------------------------------------------------------------------------|
| `database-secret`                    | PostgreSQL credentials (`DB_USERNAME`, `DB_PASSWORD`)                                         |
| `rabbitmq-secret`                    | `RABBITMQ_USERNAME`, `RABBITMQ_PASSWORD`, `RABBITMQ_ERLANG_COOKIE`                            |
| `application-secret`                 | The Keycloak client secrets of the services and the Keycloak account and seed user passwords  |
| `pki-password`                       | `PKI_STORE_PASSWORD`, the password of the keystores and truststores                           |
| `<service>-pki`, `api-gateway-pki`   | `keystore.p12` and `truststore.p12` of each service, mounted read-only in `/pki`              |
| `rabbitmq-pki`                       | Certificates of the RabbitMQ broker                                                           |
| `prometheus-pki` | `ca.crt`, `prometheus.crt` and `prometheus.key`: the client certificate used to scrape and the server certificate of the Prometheus web endpoint |
| `grafana-pki`    | `ca.crt`, `grafana.crt` and `grafana.key`: the server certificate of Grafana and the CA it trusts to reach Prometheus |
| `grafana-secret` | `GF_SECURITY_ADMIN_USER`, `GF_SECURITY_ADMIN_PASSWORD`, the Grafana administrator account |

### 7.3. Eureka registration and load balancing

**Registration.** Every pod registers in Eureka with:

- instance id `<pod IP>:<service>:<port>`, so each pod is listed separately;
- hostname equal to the **Service name** (`EUREKA_INSTANCE_HOSTNAME`);
- `EUREKA_INSTANCE_PREFER_IP_ADDRESS=false`, so the gateway connects to `https://<service>:<port>`.

The hostname must stay the Service name because the services talk to each other with mTLS and their certificates contain the Service name, not the pod IP (which changes at every rollout). With `PREFER_IP_ADDRESS=true` every call fails the TLS handshake (`No subject alternative names matching IP address`).

**Consequence for load balancing.** Since the callers connect to the Service, the distribution over the pods is done by kube-proxy, **per TCP connection**, and not by the Spring Cloud LoadBalancer. A client that keeps a pool of keep-alive connections would send all its requests to the same pod. For that reason the gateway runs with its HTTP client connection pool disabled:

```yaml
SPRING_CLOUD_GATEWAY_SERVER_WEBFLUX_HTTPCLIENT_POOL_TYPE: "DISABLED"   # api-gateway only
```

Each request then opens a new TLS connection (with mTLS), which spreads the requests over the pods at the cost of some latency. The variable name is valid for Spring Cloud Gateway 4.3 or later; with older versions it is `SPRING_CLOUD_GATEWAY_HTTPCLIENT_POOL_TYPE`, and a wrong name is silently ignored. `tests/test-replicas.sh` (check 4) confirms that every `aircraft-service` pod receives requests.

**Timing.** To shorten the time a dead pod stays in the registry (pods change IP at every rollout), the chart sets: lease renewal `10 s`, lease expiration `30 s`, registry fetch `10 s`, load-balancer cache `5 s`; and, on the Eureka servers, self-preservation off and eviction every `5 s`. These are local-environment settings; the defaults of Eureka suit a production network better.

### 7.4. Redis with Sentinel

Each business service has its own Redis (`redis-ha-aircraft`, `redis-ha-airport`, `redis-ha-flight`, `redis-ha-maintenance`, `redis-ha-route`), made of two StatefulSets:

| StatefulSet                  | Pods                         | Role                                                                           |
|:-----------------------------|:-----------------------------|:-------------------------------------------------------------------------------|
| `redis-ha-<name>`            | 3 (1 in the local environment) | Pod `-0` starts as primary, the others as replicas; each pod has a 1 Gi volume |
| `redis-ha-<name>-sentinel`   | 3 (1 in the local environment) | Monitors the primary (`<name>-primary`, quorum 2) and promotes a replica on failure |

A Redis pod that restarts asks the Sentinels who the current primary is and follows it, so an old primary comes back as a replica after a failover. Only when no Sentinel answers (about one minute) does the pod fall back to the first-start roles: pod `-0` as primary, the others as its replicas. With `redis.enforceReplicaCount: true` the chart refuses to render unless `redis.replicas` and `redis.sentinel.replicas` are `3`; `values-local.yaml` relaxes that.

**How the services connect.** The services connect through Sentinel, not through Redis Cluster. Each `<service>-config` ConfigMap carries:

```yaml
SPRING_DATA_REDIS_SENTINEL_MASTER: aircraft-primary
SPRING_DATA_REDIS_SENTINEL_NODES: redis-ha-aircraft-sentinel-0.redis-ha-aircraft-sentinel-headless.sidis.svc.cluster.local:26379,...-1...:26379,...-2...:26379
```

The node list is generated by the `sidis.redisSentinelNodes` helper (the three Sentinels through the headless Service, so the names resolve even before the Sentinels are `Ready`). The `application.properties` of each service still has `spring.data.redis.cluster.nodes=${SPRING_REDIS_CLUSTER_NODES:localhost:...}` for running outside Kubernetes. The chart never sets `SPRING_REDIS_CLUSTER_NODES`, and Spring Boot 3 gives priority to Sentinel over Cluster and standalone when `sentinel.master` is set, so those properties are ignored in the cluster.

**Replicas announce their hostname.** Every `redis-server` started by `redis.yaml` (primary and replica, with or without a Sentinel answer: four start commands) carries `--replica-announce-ip "$SELF_FQDN"`, where `SELF_FQDN` is `<pod>.redis-ha-<name>-headless.<namespace>.svc.cluster.local`. By default a replica announces its pod IP to the primary, and the Sentinel registers that IP. Pod IPs change at every restart, so the Sentinel would keep one dead entry (`s_down`, never forgotten) for each restart, and `num-slaves` would grow without bound. The Sentinels run with `resolve-hostnames yes` and `announce-hostnames yes`, so with the flag they store stable hostnames, and `get-master-addr-by-name` also returns a hostname after a failover. The flag must be in every command, including the ones that start a primary, because a primary is demoted at runtime without a restart.

**Sentinel state lives in its volume.** The template writes `/data/sentinel.conf` only if the file is empty. From then on the Sentinel rewrites it itself (current primary, known replicas and Sentinels, its `myid`), which is what keeps a failover across restarts. Two consequences:

- a change in the template (the quorum, the monitored name) does not reach an existing volume. Change it at runtime instead, on each Sentinel (`sentinel set aircraft-primary quorum 2`), or delete the Sentinel StatefulSet and its PVCs;
- a file left by a previous cluster instance (for example after `k3d cluster stop` / `start`) holds IPs that no longer exist. Pods then follow a primary that is not theirs. Recreate the StatefulSets and their PVCs (this loses the Redis data of the instance; `tests/reset-data.sh` brings the data back to the initial state).

```bash
# the primary of the aircraft Redis, as seen by Sentinel (a hostname)
kubectl -n sidis exec redis-ha-aircraft-sentinel-0 -- \
  redis-cli -p 26379 sentinel get-master-addr-by-name aircraft-primary

# replicas: the healthy ones have flags "slave"; "s_down" entries are stale
kubectl -n sidis exec redis-ha-aircraft-sentinel-0 -- \
  redis-cli -p 26379 sentinel replicas aircraft-primary

# quorum
kubectl -n sidis exec redis-ha-aircraft-sentinel-0 -- \
  redis-cli -p 26379 sentinel ckquorum aircraft-primary

# forget stale replicas (one Sentinel at a time, with a pause between them)
for i in 0 1 2; do
  kubectl -n sidis exec redis-ha-aircraft-sentinel-$i -- \
    redis-cli -p 26379 sentinel reset aircraft-primary
  sleep 30
done

# clean restart of one instance
kubectl -n sidis delete sts redis-ha-aircraft redis-ha-aircraft-sentinel
kubectl -n sidis delete pvc -l 'app in (redis-ha-aircraft,redis-ha-aircraft-sentinel)'
helm upgrade sidis deploy/helm/sidis -n sidis
```

**Validation (`tests/test-redis-sentinel.sh`)**

The script runs against one instance (`aircraft` by default) and checks, in order:

1. the Sentinels and the Redis pods are `Ready` (3 and 3), the primary answers `role master`, the quorum is reachable, the Sentinel knows 2 other Sentinels and 2 healthy replicas (`flags` exactly `slave`), and the primary has 2 connected replicas;
2. the `<service>-config` has the right master name, at least 3 Sentinel addresses and no Redis Cluster variable;
3. every pod of the service has an open connection to the current primary, read from the `client list` of the primary (the Lettuce client connects lazily, so the script sends requests through the gateway first);
4. the primary is deleted while the gateway is called every 2 seconds: a replica must be promoted, at least half of the requests must return `200`, the last 10 must all return `200`, and a key written before the failover must exist on the new primary;
5. the old pod returns `Ready` and as a replica, and the Sentinel again reports 2 healthy replicas and a reachable quorum. The total number of known replicas is printed but is not a check: the Sentinel never forgets an old entry, so it measures history, not health.

| Check                                     | Expected                                | Observed                                      |
|:------------------------------------------|:----------------------------------------|:----------------------------------------------|
| Sentinels and Redis pods ready            | 3 and 3                                 | 3 and 3                                       |
| Quorum and other Sentinels                | Reachable, 2 others                     | OK                                            |
| Service pods connected to the primary     | Every pod, at least 1 connection        | OK (2 of 2 pods)                              |
| Promotion after deleting the primary      | A replica becomes primary               | `redis-ha-aircraft-0` to `-2` after 12 s      |
| Requests during the failover              | At least half `200`; last 10 all `200`  | 30 of 30 `200`                                |
| Key written before the failover           | Present on the new primary              | Present                                       |
| Old primary after the restart             | `Ready`, as a replica                   | `Ready`, `slave`                              |

**Parameters of the script**

| Variable         | Default                 | Meaning                                                                      |
|:-----------------|:------------------------|:-----------------------------------------------------------------------------|
| `REDIS_INSTANCE` | `aircraft`              | Redis instance to test (`airport`, `flight`, `maintenance`, `route`)         |
| `API_PATH`       | `/api/hangar/aircraft`  | Endpoint called through the gateway; use one that reads Redis of the service |
| `REQUESTS`       | `30`                    | Requests during the failover (one every 2 s)                                 |
| `NO_FAILOVER`    | unset                   | If set, runs only the checks that do not change the cluster (sections 1 to 3) |
| `NS`             | `sidis`                 | Namespace                                                                    |

The test needs the full environment (3 Redis and 3 Sentinel pods per instance) and deletes the primary pod of the instance it tests. It is part of `run-all.sh`; Can also be run on its own (section 11.1).

### 7.5. Horizontal Pod Autoscaling (HPA)

The chart configures a Kubernetes Horizontal Pod Autoscaler for `maintenance-service` and for `api-gateway`. Instead of maintaining a fixed number of replicas, Kubernetes adjusts the number of pods according to CPU utilization. `templates/hpa.yaml` creates an `autoscaling/v2` resource for every service with `autoscaling.enabled: true`.

**Configuration** (the same for both, since only `enabled` is set in `values.yaml` and the template provides the defaults)

| Setting          | Value           | Description                                       |
|:-----------------|:----------------|:--------------------------------------------------|
| Minimum replicas | `2`             | The service always keeps at least two pods        |
| Maximum replicas | `5`             | The service never scales beyond five pods        |
| Metric           | CPU utilization | Scaling is based on average CPU usage             |
| CPU target       | `60%`           | Target utilization relative to the CPU request    |

| Service               | CPU request | 60% target per pod | CPU limit | Memory request | Memory limit |
|:----------------------|:------------|:-------------------|:----------|:---------------|:-------------|
| `maintenance-service` | `200m`      | about `120m`       | `1000m`   | `384Mi`        | `768Mi`      |
| `api-gateway`         | `150m`      | about `90m`        | `1000m`   | `256Mi`        | `512Mi`      |

**Scaling behaviour**

| Direction  | Setting              | Value                                    |
|:-----------|:---------------------|:-----------------------------------------|
| Scale up   | Stabilization window | `0` seconds                              |
| Scale up   | Pods policy          | Maximum 2 additional pods per 60 seconds |
| Scale up   | Percentage policy    | Maximum 100% increase per 60 seconds     |
| Scale up   | Policy selection     | `Max`                                    |
| Scale down | Stabilization window | `120` seconds                            |
| Scale down | Percentage policy    | Maximum 50% reduction per 60 seconds     |
| Scale down | Policy selection     | `Max`                                    |

The `Max` selection policy allows the HPA to use the policy that permits the largest scaling change. Scale-up has no stabilization delay, so the service reacts quickly to increased CPU demand. Scale-down waits 120 seconds to avoid removing pods too quickly when the CPU temporarily decreases. Only CPU is used: memory is deliberately not used because JVM heap memory can remain allocated after the traffic decreases.

**Helm configuration**

```yaml
services:
  maintenance-service:
    autoscaling:
      enabled: true          # minReplicas 2, maxReplicas 5, targetCPUUtilizationPercentage 60 (defaults)
  api-gateway:
    autoscaling:
      enabled: true
```

Any of `minReplicas`, `maxReplicas` and `targetCPUUtilizationPercentage` can be added under `autoscaling` to override the defaults. When the HPA is enabled, the Deployment has no fixed `spec.replicas` and the HPA controls the number of replicas (this also means that `values-local.yaml` must set a lower `minReplicas` for the light environment to have a single pod).

**Metrics Server**

The cluster requires Metrics Server (included in k3s) to provide CPU metrics to the HPA. Without resource metrics, the autoscaler cannot calculate the desired number of replicas.

```bash
kubectl top nodes
kubectl top pods -n sidis
kubectl get hpa -n sidis
kubectl describe hpa maintenance-service -n sidis
```

The `TARGETS` column should show the current CPU utilization compared with the configured target of `60%`.

**Validation (`tests/test-hpa.sh`)**

The HPA of `maintenance-service` was tested by generating CPU load inside the running pods and monitoring the number of replicas. The test verified the scale-up and the scale-down.

| Check              | Expected          | Observed |
|:-------------------|:------------------|:---------|
| Initial replicas   | 2                 | 2        |
| Scale-up           | Up to 5           | 4, then 5 |
| Maximum replicas   | 5                 | 5        |
| Scale-down         | Return to minimum | 2        |
| Minimum replicas   | 2                 | 2        |
| CPU target         | 60%               | 60%      |
| Checks passed      | All               | 14       |
| Checks failed      | 0                 | 0        |

```text
SuccessfulRescale New size: 4 reason CPU above target
SuccessfulRescale New size: 5 reason CPU above target
SuccessfulRescale New size: 2 reason All metrics below target

PASS 14   FAIL 0   WARN 0
initial: 2   peak: 5   final: 2   min: 2   max: 5   target: 60
```

**Operational commands**

```bash
kubectl get hpa -n sidis
kubectl get deployment maintenance-service -n sidis -w          # watch replica changes
kubectl top pods -n sidis                                       # pod CPU usage
kubectl get events -n sidis --sort-by='.lastTimestamp'          # HPA events
```

### 7.6. Canary deployment (`flight-service`)

`flight-service` is released with a canary strategy: the new version runs next to the stable one, receives a growing share of the traffic, is validated, and is then promoted or rolled back.

**How it works**

The chart renders two Deployments for `flight-service`, behind the same Service:

| Deployment              | Label          | Image                                          | Replicas                         |
|:------------------------|:---------------|:-----------------------------------------------|:---------------------------------|
| `flight-service`        | `track=stable` | `flight-service:<services.flight-service.tag>` | `total - canary replicas`        |
| `flight-service-canary` | `track=canary` | `flight-service:<canary.flight-service.tag>`   | `canary.flight-service.replicas` |

The Service selects only `app: flight-service` (no `track`), so it routes to both versions and kube-proxy spreads the connections over all the pods (section 7.3). The share of traffic received by the canary is therefore, approximately, the share of pods it represents:

| Total pods | Canary pods | Canary traffic |
|:-----------|:------------|:---------------|
| 4 (full)   | 1           | 25%            |
| 4 (full)   | 2           | 50%            |
| 3 (local)  | 1           | 33%            |
| 3 (local)  | 2           | 66%            |

The granularity is `1 / total pods`; a 10% step would need ten pods. Total pods stay constant during the process: when the canary grows, the stable Deployment shrinks by the same amount.

**Helm configuration**

```yaml
image:
  registry: ""
  tag: latest         # stable version (falls back to image.tag)
  pullPolicy: IfNotPresent

services:
  flight-service:
    replicas: 4          # total pods (3 in values-local.yaml)

canary:
  flight-service:
    enabled: false       # true creates flight-service-canary
    tag: v2              # new version
    replicas: 1          # canary pods
```

Only the services listed under `canary:` get the `track` label and the second Deployment. The pods also receive the Micrometer tags `track` and `version`, so both versions can be compared in Prometheus:

```text
sum by (track) (rate(http_server_requests_seconds_count{app="flight-service"}[1m]))
sum by (track) (rate(http_server_requests_seconds_count{app="flight-service",status=~"5.."}[1m]))
```

**Contracts during a canary**

Stable and canary pods of `flight-service` (the Saga orchestrator) run at the same time and share the reply queue `flight-service.sfo.replies`, so a reply to a command sent by one version may be consumed by the other. For this reason:

* a new version may add optional fields, but must not remove or rename fields, or change their types;
* `schemaVersion` stays `1` during a rollout: both the orchestrator and `aircraft-service` reject any other value, so a new version needs consumers that accept both versions to be deployed first;
* the contract tests (`contracts/README.md`) must pass in CI before the canary image is released.

The contract tests check each version against the contracts in its own commit; they do not replace the canary validation.

**Release procedure (`tests/test-canary.sh`)**

Both tags must exist in the cluster (section 5, step 4).

```bash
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
3. validates the canary: no container restarts, every canary pod `Ready`, and Eureka lists the expected number of `FLIGHT-SERVICE` instances.

The actuator endpoints of the services need a client certificate (mTLS), so they cannot be called with a plain `curl`; the readiness used by the validation is the one reported by Kubernetes.

If every step passes, the canary is **promoted**: the stable Deployment is upgraded to the new tag with a normal rolling update and the canary Deployment is removed. If the upgrade or a validation fails, the **rollback** runs automatically.

**Rollback**

The stable Deployment is never touched while the canary runs, so the rollback only removes the canary: it is scaled to 0 (immediate effect), the release is upgraded with `canary.flight-service.enabled=false` and the Deployment is deleted. Traffic goes back to the stable pods only. After a promotion, use `helm rollback sidis <revision>` to go back to the previous version.

**Parameters of the script**

| Variable       | Default                                 | Meaning                                                           |
|:---------------|:----------------------------------------|:------------------------------------------------------------------|
| `CANARY_TOTAL` | `4`                                     | Total `flight-service` pods (3 with `values-local.yaml`)          |
| `CANARY_STEPS` | `1 2`                                   | Canary pods in each step                                          |
| `SOAK`         | `60`                                    | Seconds of observation per step                                   |
| `HELM_TIMEOUT` | `5m`                                    | Timeout of each `helm upgrade --wait`                             |
| `VALUES_FILE`  | `values.yaml` of the chart              | Values file passed with `-f` (empty = none)                       |
| `STABLE_TAG`   | current tag of the `flight-service` Deployment | Tag expected before the test                               |
| `NEW_TAG`      | none with the stable tag `latest`: set it explicitly | Tag released by the test; without `NEW_TAG` the script asks for it |

With the stable tag `latest`, pass the new tag: `NEW_TAG=v2 ./test-canary.sh`. For the light environment: `NEW_TAG=v2 VALUES_FILE="$(pwd)/../values-local.yaml" CANARY_TOTAL=3 ./test-canary.sh`. Without an argument, the script runs the complete test: a successful release (`STABLE_TAG` to `NEW_TAG`) and a failed one (non-existent image) that must end in rollback, and writes the output to `canary-results-<date>.txt`.

**Validation**

| Check                      | Expected                      | Observed                   |
|:---------------------------|:------------------------------|:---------------------------|
| Canary at 25% and at 50%   | Pods `Ready`, 0 restarts      | OK in both steps           |
| Eureka instances           | 4 (stable + canary)           | 4                          |
| Promotion                  | Stable tag is the new one     | `latest` to `v2`, 4 pods ready |
| Canary after promotion     | Removed                       | Removed                    |
| Failed release (bad image) | Refused, automatic rollback   | Refused after the timeout  |
| Stable after the failure   | Unchanged, 4 pods ready       | `v2`, 4 pods ready         |

**Notes**

- **First installation.** The selector of a Deployment is immutable. The first time the chart is applied over an older release, `flight-service` gains the `track: stable` label and the upgrade fails with `field is immutable`. Delete the Deployment once (`kubectl -n sidis delete deploy flight-service`) and upgrade again.
- **Images.** The canary tag (`v2`) must exist in the cluster (`k3d image import`), otherwise the pods stay in `ImagePullBackOff`. With `image.registry` set, the tag must exist in the registry.
- **Persisting a promotion.** The script sets the tag and the replicas with `--set`. After a promotion, update `services.flight-service.tag` in `values.yaml`, otherwise the next plain `helm upgrade` goes back to the old tag.
- **Replicas after the test.** Run the script with the same environment you want to keep (`CANARY_TOTAL=4` with `values.yaml`, `3` with `values-local.yaml`); otherwise `flight-service` ends with a different number of pods than the values file defines.
- **Failed upgrades.** Helm compares a new upgrade with the last *successful* revision, so a canary created by a failed upgrade is not removed by the next one. The rollback deletes the canary Deployment explicitly for that reason.
- **Compatibility.** During the process both versions serve requests at the same time (and a client may hit either one), so a new version must stay compatible with the messages and contracts of the stable one.

### 7.7. Rolling update

All Deployments use `strategy: RollingUpdate` with `maxSurge: 25%` and `maxUnavailable: 25%`. With two replicas this means: Kubernetes may create one extra pod (25% rounds up) and may not take any pod out of service (25% rounds down to 0), so a rollout keeps the service available the whole time.

`tests/test-rolling-update.sh` restarts `maintenance-service` (`kubectl rollout restart`) with its HPA active and checks that the Deployment never goes below the required available pods, never exceeds the allowed total, finishes with every pod updated, `Ready` and `Available`, and that the HPA limits are unchanged.

---

## 8. Probes, resources and health

| Probe       | Endpoint                     | Behaviour                                                           |
|:------------|:-----------------------------|:--------------------------------------------------------------------|
| `startup`   | `/actuator/health/liveness`  | Checked every 5 s, tolerates up to 6 minutes (JVM start under load) |
| `liveness`  | `/actuator/health/liveness`  | Restarts the container if it stops answering                        |
| `readiness` | `/actuator/health/readiness` | Removes the pod from the Service until it is ready                  |

Liveness depends on nothing external; readiness of the business services also checks PostgreSQL and RabbitMQ (`db`, `rabbit`), and of the gateway only its own state (#61, [observability-metrics-and-alerts.md](../../docs/observability-metrics-and-alerts.md) section 2). The business services require a client certificate (mTLS, `client-auth=need`) and the kubelet has none, so they use **`tcpSocket` probes** on their port (`probe: tcp` in `values.yaml`): their readiness group is not used by Kubernetes until a management port without mTLS is added. The gateway uses `httpGet` probes with `scheme: HTTPS`; the Eureka nodes use plain `httpGet`. The infrastructure uses native probes: `pg_isready` (PostgreSQL), `redis-cli ping` (Redis and Sentinel), `rabbitmq-diagnostics` (RabbitMQ), Keycloak's management port `9000` (`/health/started`, `/health/live`, `/health/ready`), and the health endpoints of Prometheus (`/-/ready`, `/-/healthy`) and Grafana (`/api/health`), both with `scheme: HTTPS`.

Every container has CPU and memory `requests` and `limits` (`defaults.resources` for the business services and the gateway: request `150m` / `256Mi`, limit `1000m` / `512Mi`; `maintenance-service` has its own values). The JVM runs with `-Xmx256m` (from the Dockerfile), `-XX:TieredStopAtLevel=1` and `-XX:+UseSerialGC` (from `JAVA_TOOL_OPTIONS`) to start faster and use less memory.

---

## 9. Access from the host

### 9.1. Ingress (the gateway)

The gateway is reached through Traefik, the ingress controller that k3s installs. `templates/ingress.yaml` creates a Traefik `IngressRouteTCP` on the `websecure` entry point with **TLS pass-through**: Traefik forwards the encrypted connection to the gateway without decrypting it, so TLS still ends at the gateway. This is the same design as HAProxy in TCP mode on the five PCs.

| Entry                          | Host (TLS server name)        | Target             |
|:-------------------------------|:------------------------------|:-------------------|
| Gateway                        | `gateway.localhost`           | `api-gateway:7979` |
| Any other name or IP           | `localhost`, `127.0.0.1`, …   | `api-gateway:7979` |

Both routes go to the `api-gateway` Service, which spreads the connections over its replicas. The cluster maps port `8443` of the host to port `443` of Traefik (section 5):

```bash
curl -k https://localhost:8443/api/hangar/aircraft
curl -k https://gateway.localhost:8443/api/hangar/aircraft
# if the name does not resolve on the host:
curl -k --resolve gateway.localhost:8443:127.0.0.1 https://gateway.localhost:8443/api/hangar/aircraft
```

Requests need a token from Keycloak like any other call (`401` without one). The hostname is set in `ingress.hosts.gateway1` in `values.yaml`; `ingress.enabled: false` removes the Ingress. The `IngressRouteTCP` is a Traefik resource (`ingress.apiVersion`, default `traefik.io/v1alpha1`); a standard Kubernetes `Ingress` cannot pass TLS through to the backend.

### 9.2. Port-forward (everything else)

Only the gateway is published. Use `kubectl port-forward` for the rest (it blocks the terminal; open one per terminal or send it to the background with `&`):

| What               | Command                                                       | URL                                    |
|:-------------------|:--------------------------------------------------------------|:---------------------------------------|
| Keycloak           | `kubectl -n sidis port-forward svc/keycloak 8180:8180`        | `http://localhost:8180`                |
| Eureka             | `kubectl -n sidis port-forward svc/discovery-node1 8761:8761` | `http://localhost:8761`                |
| Prometheus         | `kubectl -n sidis port-forward svc/prometheus 9090:9090`      | `https://localhost:9090/targets`       |
| Grafana            | `kubectl -n sidis port-forward svc/grafana 3000:3000`         | `https://localhost:3000`               |
| Jaeger             | `kubectl -n sidis port-forward svc/jaeger 16686:16686`        | `http://localhost:16686`               |
| Loki (API only)    | `kubectl -n sidis port-forward svc/loki 3100:3100`            | `http://localhost:3100/ready`          |
| A gateway directly | `kubectl -n sidis port-forward svc/api-gateway 7979:7979`     | `https://localhost:7979`               |

Prometheus and Grafana use certificates signed by the project CA, valid for `localhost` and `127.0.0.1`. With `curl`, pass the CA: `curl --cacert pki/out/ca/ca.crt https://localhost:9090/-/healthy`. A browser warns until `pki/out/ca/ca.crt` is imported as a trusted authority (never import `ca.key`).

A port-forward to a Service connects to a single pod and stays on it, so it does not show the balance between replicas.

Keycloak's hostname is fixed to `http://keycloak:8180`, so every token has the issuer `http://keycloak:8180/realms/aisafe`, which is also what the services expect. To use the Keycloak admin console in a browser, add `127.0.0.1 keycloak` to `/etc/hosts`. Token requests with `curl` against `localhost:8180` work without it.

Stop all port-forwards with `pkill -f "kubectl.*port-forward"`.

---

## 10. Observability

Prometheus discovers the pods of the business services and of the gateway through the Kubernetes API (annotations `prometheus.io/scrape`, `path`, `port`, `scheme`) and scrapes them over HTTPS with the client certificate of `prometheus-pki`. The two Eureka nodes are scraped over HTTP. RabbitMQ is scraped on `rabbitmq:15691` (HTTPS, client certificate): `/metrics` for the totals and `/metrics/detailed` for the depth of each queue. The alert rules (`SidisLatencyP95Above500ms`, `SidisCircuitBreakerOpen`, `SidisSagaCompensationRateAbove5Percent`) are under `https://localhost:9090/alerts`; their runbook is in [observability-metrics-and-alerts.md](../../docs/observability-metrics-and-alerts.md). The Prometheus web endpoint is served over HTTPS (`--web.config.file`, `tls_server_config` in `web.yml`) with the same `prometheus-pki` certificate. In `https://localhost:9090/targets` every target must be `UP`.

| Query                                                                       | Shows                        |
|:----------------------------------------------------------------------------|:-----------------------------|
| `up`                                                                        | Scrape status of each target |
| `jvm_memory_used_bytes{area="heap"}`                                        | Heap per pod                 |
| `process_cpu_usage`                                                         | CPU per JVM                  |
| `sum by (pod) (http_server_requests_seconds_count{app="aircraft-service"})` | Requests handled per pod     |
| `sum by (track) (rate(http_server_requests_seconds_count{app="flight-service"}[1m]))` | Canary vs stable traffic |

The request counters are cumulative since the pod started, so compare two readings (before and after) to see how much traffic a test produced. The scripts in `tests/` do this (`prom_snapshot` in `lib.sh`): they query `https://localhost:9090` and validate the certificate with `pki/out/ca/ca.crt`.

### 10.1. Grafana

Grafana is the dashboard layer on top of Prometheus. It runs as a single Deployment (`grafana`, port `3000`) and is not published through the Ingress; use the port-forward of section 9.2.

| Item        | Value                                                                                                                                                                      |
|:------------|:---------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Image       | `monitoring.grafana.image` (`grafana/grafana:11.2.0`)                                                                                                                      |
| Login       | `GF_SECURITY_USER` / `GF_SECURITY_PASSWORD` from the `.env`, stored in `grafana-secret`                                                                                    |
| Protocol    | HTTPS (`GF_SERVER_PROTOCOL=https`), certificate and key from `grafana-pki`, mounted in `/etc/grafana/pki`                                                                  |
| Datasources | Prometheus (default, `https://prometheus:9090`), Loki (`http://loki:3100`) and Jaeger (`http://jaeger:16686`), provisioned from the `grafana-datasources` ConfigMap       |
| Dashboards  | *SIDIS - Serviços (HTTP)*, *SIDIS - RabbitMQ (filas)* and *SIDIS - Sagas (SFO)*, provisioned from `grafana-dashboards` (folder SIDIS, read-only in the UI)
| Persistence | None. Dashboards created in the UI are lost when the pod restarts                                                                                                          |

The credentials are not in `values.yaml`. `create-secrets.sh` creates `grafana-secret` with the keys that Grafana reads directly, and the Deployment takes them with `secretKeyRef`.

The datasource uses HTTPS. The Prometheus certificate has `prometheus` in its SANs and Grafana trusts the project CA through `SSL_CERT_FILE=/etc/grafana/pki/ca.crt`, so no certificate is copied into the ConfigMap. `SSL_CERT_FILE` replaces the system trust store of the Grafana container: it is enough for this datasource, but a datasource on a public HTTPS site would stop working. The pod uses `fsGroup: 472` (the Grafana user) so that it can read the private key mounted from the Secret.

Grafana reads the admin credentials only when it creates its database. Since there is no volume, changing the password in the `.env` is applied after re-running the script and restarting the pod (the Secret is not part of `checksum/config`):

```bash
bash deploy/helm/sidis/scripts/create-secrets.sh
kubectl -n sidis rollout restart deploy/grafana
```

The provisioned dashboards are in **Dashboards → SIDIS**; to change one, edit its JSON in `files/dashboards/` and run `helm upgrade`. For ad-hoc queries, open `https://localhost:3000`, log in, and use **Explore** with the queries from the table above (for example `sum by (pod) (http_server_requests_seconds_count{app="aircraft-service"})`).

### 10.2. Traces and logs (Jaeger and Loki)

The gateway and the five business services send their spans to `jaeger` and their logs to `loki` over OTLP HTTP. The endpoints come from `application-config`. A request is one trace across the gateway, the services, gRPC and RabbitMQ, and every log line carries its `trace_id`.

| Item        | Jaeger                                               | Loki                                                             |
|:------------|:-----------------------------------------------------|:-----------------------------------------------------------------|
| Image       | `monitoring.jaeger.image` (`jaegertracing/jaeger:2.13.0`) | `monitoring.loki.image` (`grafana/loki:3.6.3`)               |
| Storage     | In memory, at most 5 000 traces (`files/jaeger-config.yaml`, ConfigMap `jaeger-config`); lost when the pod restarts | PVC `data` of `monitoring.loki.storage` (`2Gi`)                  |
| Retention   | Until the pod restarts                               | 7 days (`retention_period: 168h` in `files/loki-config.yaml`)    |
| Resources   | `monitoring.jaeger.resources` (256Mi / 512Mi)        | `monitoring.loki.resources` (256Mi / 512Mi)                      |

To follow a request:

1. Open Grafana (port-forward of section 9.2).
2. In **Explore → Loki**, run `{service_name=~".+"} | trace_id="<traceId>"` to see the logs of every pod that handled it.
3. Click the `trace_id` link to open the trace in Jaeger. Or open `http://localhost:16686` and search by trace ID.

Tokens, passwords and client secrets are masked in the services before export. The RGPD rules, LogQL examples and a diagnosis guide are in [observability-tracing-and-logs.md](../../docs/observability-tracing-and-logs.md).

---

## 11. Tests

Every deployment test is a script in `../helm/sidis/tests`. They share `lib.sh` (the checks, the port-forwards, the Keycloak token and the Prometheus queries) and read the passwords from the `.env` file in the repository root (or from `AISAFE_*_PASSWORD` in the environment) and validate the Prometheus certificate with `pki/out/ca/ca.crt`read the passwords from the `.env` file in the repository root (or from `AISAFE_*_PASSWORD` in the environment) and validate the Prometheus certificate with `pki/out/ca/ca.crt`. The default namespace is `sidis` (`NS`). Each script prints `OK` or `FALHA` per check and exits with a non-zero code when a check fails.

| Script                   | What it proves                                                                                                                                                  | Expected result                                                  |
|:-------------------------|:----------------------------------------------------------------------------------------------------------------------------------------------------------------|:-----------------------------------------------------------------|
| `smoke-test.sh`          | Keycloak answers, the `planner` token is issued, the gateway returns `401` without a token, `200` with it and `403` on an `ADMIN`/`AUDITOR` endpoint            | Chain Keycloak → gateway → Eureka → service → PostgreSQL / Redis |
| `test-replicas.sh`       | Every service has the expected ready replicas (HPA minimum for `maintenance-service` and `api-gateway`, 4 for `flight-service`), Eureka lists them, and every `aircraft-service` pod receives requests | `13` checks OK; each pod receives at least 5 of 40 requests |
| `test-ingress.sh`        | The Ingress on port `8443` answers (`401` without token, `200` with it), the gateway has at least 2 ready replicas and the requests reach at least 2 of them     | Traffic on at least two gateway pods                             |
| `test-resilience.sh`     | Deletes one `aircraft-service` pod; the service keeps answering through the other, the last 10 requests are `200` and the Deployment returns to 2 ready        | Short window of errors, then only `200`                          |
| `test-redis-sentinel.sh` | The Sentinels and Redis pods are healthy, the services are configured for Sentinel (not Cluster) and connected to the primary, and a real failover (the primary pod is deleted) is survived with the data intact (section 7.4) | Promotion in seconds, the last 10 requests `200`, the old pod back as a replica |
| `test-hpa.sh`            | Generates CPU load and verifies automatic scale-up and scale-down of `maintenance-service` (about 10 minutes)                                                   | Scales from 2 to 5 replicas and returns to 2; all checks pass    |
| `test-rolling-update.sh` | Restarts `maintenance-service` with the HPA active; availability and surge limits are respected                                                                 | Rollout completes, no violations                                 |
| `test-canary.sh`         | Canary release of `flight-service`: successful promotion and failed release with automatic rollback (about 10 minutes)                                          | Promotion and rollback checks pass                               |
| `test-failure-participant.sh` | Stops one `aircraft-service` pod (`one`) or all of them for 40 s (`all`) with SFO Sagas in progress (1 to 3 minutes) | Every accepted Saga ends, no duplicates or bookings left behind, the service answers again ([results](../../docs/failure-experiments.md)) |
| `test-failure-rabbitmq.sh` | Restarts RabbitMQ (`restart`), kills its pod (`kill`) or stops it for 100 s (`outage`) with at least 10 SFO Sagas in progress, variant F1 (1 to 3 minutes) | The same checks. `outage` can fail because of slots left booked, a known problem ([details](../../docs/failure-experiments.md#52-outage-longer-than-the-sagas-wait)) |
| `run-postman.sh`         | The Postman collection of the CI pipeline passes against the cluster (Newman)                                                                                   | Newman exit code `0`                                             |
| `run-java-tests.sh`      | The Java tests pass against the cluster (section 11.2)                                                                                                          | Maven `BUILD SUCCESS`                                            |
| `reset-data.sh`          | Recreates the five databases, flushes the Redis instances and restarts the business services, to return to the initial data                                    | "Dados repostos."                                                |
| `run-all.sh`             | Runs the selected scripts in sequence (the default set plus the flags of section 11.1) and prints a summary; `reset-data.sh` is run on its own | Every script `OK`                                  |

### 11.1. Running them

```bash
cd deploy/helm/sidis/tests
./run-all.sh                          # smoke-test, test-replicas, test-ingress
./run-all.sh --resilience --postman   # plus the pod deletion and the Postman collection
./run-all.sh --hpa --rolling --canary --sentinel # the tests that change the cluster, always run last
./run-all.sh --failures               # an aircraft-service pod and RabbitMQ stopped with Sagas in progress
./test-ingress.sh                     # one test alone

# Redis Sentinel (also part of run-all.sh; the failover deletes the primary pod of the instance)
./test-redis-sentinel.sh                          # instance aircraft
REDIS_INSTANCE=route API_PATH=/api/... ./test-redis-sentinel.sh   # another instance and an endpoint that uses its Redis
NO_FAILOVER=1 ./test-redis-sentinel.sh            # read-only checks

# Light environment (values-local.yaml, 1 replica per service):
EXPECTED_REPLICAS=1 ./run-all.sh
```

`run-all.sh` flags: `--postman`, `--java`, `--resilience`, `--hpa`, `--rolling`, `--canary`, `--sentinel`, `--failures`. The ones that change the cluster (`--resilience`, `--sentinel`, `--hpa`, `--rolling`, `--canary`, `--failures`) run after the read-only tests.

Notes:

- **Gateway `503` after a rollout.** For up to two minutes after pods are replaced, the gateway can still hold the IP of a pod that no longer exists (Eureka cache). If a check fails with `500` or `503` right after an upgrade, wait and run it again.
- **Load balance.** `test-replicas.sh` and `test-ingress.sh` measure the increase of the Prometheus counters during the test, and wait for the 15-second scrape (`SCRAPE_WAIT`, 20 s by default). Each takes about a minute.
- **Resilience.** During the 60 seconds of `test-resilience.sh`, some requests can fail (`500` or `503`) until the gateway refreshes its cache (about 10 seconds with the settings of section 7.3). The test accepts that window.
- **Redis failover.** `test-redis-sentinel.sh` takes about two minutes (30 requests, one every 2 s, plus the recovery of the old pod). If the endpoint does not read the Redis of the instance, the `200` responses during the failover prove nothing about Redis; the connection check (check 3) does.
- **Canary and environment.** `test-canary.sh` changes the release with `helm upgrade`; run it with the values of the environment you are testing (section 7.6).
- **Failure experiments.** `test-failure-participant.sh` and `test-failure-rabbitmq.sh` create aircraft and flights and write a log per run to `target/failure-experiments/` (`OUT_DIR`). `--failures` runs only the modes `one` and `restart`; run the other modes (`all`, `kill`, `outage`) on their own.
- **Postman data.** The collection creates data, so a second run against the same databases can fail on duplicates. To start from the initial data:

  ```bash
  ./reset-data.sh -y
  # or, from empty volumes:
  helm uninstall sidis -n sidis
  kubectl -n sidis delete pvc --all
  helm install sidis deploy/helm/sidis -n sidis
  ```

### 11.2. Java tests

The CI pipeline runs `./mvnw verify` against processes started on the runner (Spring profile `test`, everything on `localhost`). `run-java-tests.sh` reproduces that layout with the cluster: it forwards to `localhost` the ports the tests expect (the gateway `7979`, Keycloak `8180`, both Eureka nodes `8761` and `8762`, the five services and their gRPC ports), exports the seed passwords and client secrets, and runs `./mvnw -fae clean package verify` (`--fail-at-end`, so a module with failures does not stop the others). At the end it lists the test classes with failures or errors.

```bash
./run-java-tests.sh          # mode http (default): only the *HttpTest classes
./run-java-tests.sh all      # every test
```

| Mode   | Runs                                                        | Needs                                                           |
|:-------|:------------------------------------------------------------|:----------------------------------------------------------------|
| `http` | The end-to-end tests that call the gateway (`*HttpTest`)    | The cluster, everything `1/1`                                   |
| `all`  | Every test, including the repository tests (`@DataJpaTest`) | The cluster plus PostgreSQL and RabbitMQ forwarded to localhost |

Limits to keep in mind:

- The repository tests of each module use PostgreSQL on `localhost`. Pointed at the live databases of the cluster, they mix test data with the data of the environment; they are meant to run against empty databases, as the CI pipeline does.
- The Redis instances are not forwarded. Tests that start their own Spring context with the `test` profile use a standalone Redis on `localhost`, which is not available against the cluster.
- The tokens issued by the cluster's Keycloak have the issuer `http://keycloak:8180/realms/aisafe`. Add `127.0.0.1 keycloak` to `/etc/hosts` so that tests that validate the issuer find the same name.
- `clean` deletes the JARs, and a failed run does not rebuild them. Before building the images again, run `./mvnw clean package -DskipTests`.

---

## 12. Troubleshooting

| Symptom                                              | Cause and fix                                                                                                                                                                  |
|:-----------------------------------------------------|:-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `permission denied ... docker.sock`                  | The user is not in the `docker` group of the current session. Log out and in, or use `newgrp docker`.                                                                          |
| `ErrImagePull` / `ImagePullBackOff`                  | The image was not imported. Run `k3d image import <image>:latest -c sidis-local` (also for `busybox:1.36` and the `flight-service` tag `v2`).                         |
| `secret "..." not found` / pods stay in `ContainerCreating` | The Secrets were not created. Run `bash pki/generate-certs.sh` and `bash deploy/helm/sidis/scripts/create-secrets.sh` before `helm install`.                            |
| Pods stay in `Init:0/1`                              | A dependency (Eureka, Keycloak, PostgreSQL or RabbitMQ) is not ready. `kubectl -n sidis logs <pod> -c wait-for-dependencies` names it.                                         |
| `CrashLoopBackOff` right after install               | Services started before their dependencies. Wait for the init containers; check `kubectl -n sidis logs <pod> --previous`.                                                      |
| Startup probe `404`                                  | The service has no `spring-boot-starter-actuator`, or the health probes are not enabled.                                                                                       |
| Gateway returns `500`/`503` for every request after `PREFER_IP_ADDRESS=true` | The certificates have the Service name and not the pod IP (`No subject alternative names matching IP address`). Keep `EUREKA_INSTANCE_PREFER_IP_ADDRESS=false` (section 7.3). |
| All requests reach the same replica                  | The gateway reuses keep-alive connections to the Service. Check that the connection pool is disabled and that the variable name matches the Spring Cloud Gateway version (section 7.3). |
| `500 Unable to connect to Redis`                     | Check the primary with `kubectl -n sidis exec redis-ha-aircraft-sentinel-0 -- redis-cli -p 26379 sentinel get-master-addr-by-name aircraft-primary` and the logs of `redis-ha-aircraft-0`. |
| A Redis or Sentinel pod in `CrashLoopBackOff`        | `kubectl -n sidis logs redis-ha-aircraft-0`. If the Sentinel configuration in the volume is stale (for example after changing the replica count), delete the StatefulSets and their PVCs. |
| The Sentinel answers with an IP that belongs to no pod (`test-redis-sentinel.sh` fails at "o Sentinel devolve o primary") | The `sentinel.conf` in the volume comes from a previous cluster instance (for example after `k3d cluster stop` / `start`) and the Redis pods follow a primary that is not theirs. Recreate the Redis and Sentinel StatefulSets and their PVCs (section 7.4). Compare `kubectl -n sidis get pods -l app=redis-ha-aircraft -o wide` with the address from `sentinel get-master-addr-by-name`. |
| The Sentinel knows more replicas than exist (`num-slaves` grows, entries in `s_down`) | Replicas announced their pod IP and every restart left a dead entry. Check that every `redis-server` command in `redis.yaml` has `--replica-announce-ip "$SELF_FQDN"` (section 7.4), then run `sentinel reset <name>-primary` on each Sentinel, one at a time. |
| `sentinel masters` shows `quorum 1` instead of 2     | The volume holds a `sentinel.conf` written before the quorum was changed (the template only writes an empty file). Run `sentinel set <name>-primary quorum 2` on each Sentinel, or recreate the volumes. |
| `Redis Sentinel requires exactly 3 Sentinel instances` | `redis.enforceReplicaCount` is true and the replica counts are not 3. Use the full values, or `values-local.yaml` for the light environment.                                  |
| `500` / `503` for 1 to 2 minutes after a rollout     | The gateway still holds the IP of a pod that no longer exists (Eureka cache). Wait, then retry.                                                                                |
| `409 Airport does not exist` when creating a route   | `route-service` cannot see the airport: check `kubectl -n sidis logs deploy/route-service` and `deploy/airport-service`, and whether the RabbitMQ projection into Redis is up to date. |
| HPA shows `<unknown>` in `TARGETS`                   | Metrics Server is not answering (`kubectl top pods -n sidis`), or the container has no CPU request.                                                                            |
| `field is immutable` on `helm upgrade`               | The selector of `flight-service` changed (section 7.6). Delete the Deployment once and upgrade again.                                                                          |
| `no matches for kind "IngressRouteTCP"`              | Traefik is missing or uses another API group. `kubectl get crd \| grep -i traefik`; set `--set ingress.apiVersion=<group>/v1alpha1` or `--set ingress.enabled=false`.          |
| `connection refused` on `https://localhost:8443`     | The port is not mapped. `k3d cluster edit sidis-local --port-add "8443:443@loadbalancer"`; check `kubectl -n kube-system get svc traefik`.                                     |
| Ingress answers with an empty reply                  | The gateway pods are not ready (`kubectl -n sidis get pods -l app=api-gateway`) or the TLS handshake with the gateway fails.                                                   |
| `database "x_db" does not exist`                     | `init.sql` only runs on an empty volume. Delete the PVC and the pod (`kubectl -n sidis delete pvc --all`), or recreate the databases with `tests/reset-data.sh`.               |
| Pods `OOMKilled` or the machine swaps heavily        | Not enough memory. Use `values-local.yaml` (1 replica) or increase the swap.                                                                                                   |
| `address already in use` on a port-forward           | An old port-forward is still running: `pkill -f "kubectl.*port-forward"`.                                                                                                      |
| `secret "grafana-secret" not found` / `"grafana-pki" not found` / Grafana in `CreateContainerConfigError` | The Secret was not created. Run `bash deploy/helm/sidis/scripts/create-secrets.sh` and restart the pod. |
| Grafana login fails after changing the password in `.env` | The Secret is only read at start. Re-run `create-secrets.sh` and `kubectl -n sidis rollout restart deploy/grafana`. |
| Grafana shows `Bad Gateway`, or the datasource test fails with `x509: certificate signed by unknown authority` | The datasource URL must be `https://prometheus:9090` and Grafana must trust the CA: check `SSL_CERT_FILE=/etc/grafana/pki/ca.crt` in the Deployment and `ca.crt` in `grafana-pki`. A scheme mismatch (`http://` to the HTTPS Prometheus) gives `Client sent an HTTP request to an HTTPS server`. |
| Grafana panels are empty | Check that every target is `UP` in `http://localhost:9090/targets`, and that the time range of the panel covers the last 2 days (retention is `2d`). |
| Grafana fails with `x509: certificate specifies an incompatible key usage` | The Prometheus certificate has no `serverAuth` (generated when it was client-only). `rm -rf pki/out/prometheus`, run `bash pki/generate-certs.sh`, `create-secrets.sh` and `helm upgrade` (section 6). |
| Prometheus or Grafana never becomes `Ready` | The probes use `scheme: HTTPS`. Check the logs and that `prometheus-pki` / `grafana-pki` exist. `permission denied` on a `.key` means the pod cannot read the mounted key (the Deployments set `fsGroup`; the key also needs `chmod 644` for docker-compose). |
| Tests print `ERRO prom_snapshot: ...` | Either `pki/out/ca/ca.crt` is missing (`bash pki/generate-certs.sh`), the `prometheus:9090` port-forward is not up, or the CA no longer matches the one in `prometheus-pki` (CA regenerated with `--force`: re-run `create-secrets.sh` and `helm upgrade`). |

---

## 13. Known limitations

- **Ingress.** Only the gateway is published, through Traefik with TLS pass-through on host port `8443`. The other components (Keycloak, Eureka, Prometheus, Grafana, Jaeger, Loki) are reached with `kubectl port-forward`. The gateway keeps its own TLS.
- **Load balancing.** Services are reached through their Kubernetes Service, so the distribution is done by kube-proxy per TCP connection. It depends on the gateway not pooling connections, which costs a new TLS handshake per request. A per-pod distribution by Spring Cloud LoadBalancer would need certificates valid for the pod IPs.
- **Redis.** One primary and two replicas per service, with Sentinel. Failover is automatic (about 12 seconds in the test of section 7.4), but a client may see errors for a few seconds while a new primary is elected. The Sentinels keep their state in volumes: a change in the template does not reach an existing volume, and a volume left by a previous cluster instance must be recreated (section 7.4). A Sentinel never forgets an old replica on its own, so after incidents the total it reports can exceed the number of healthy replicas until `sentinel reset` is run.
- **RabbitMQ.** One broker, no clustering, no persistent volume.
- **PostgreSQL.** One instance with a 1 Gi volume and no replication.
- **Keycloak.** Dev mode, embedded store, HTTP. The realm is re-imported at every start, and changes made in the admin console are lost on restart.
- **Eureka.** Two nodes with self-preservation disabled and short leases, which is convenient locally but not suited to an unreliable network.
- **Secrets.** Created by a script outside the chart. Real secrets must be supplied at install time and never committed.
- **Failure window.** After a pod is lost or replaced, requests routed to its old IP can fail for a few seconds (section 11.1). Removing that window would need retries in the gateway.
- **Java tests.** The repository tests are not meant to run against the live databases of the cluster, and Redis is not reachable from outside (section 11.2).
- **Single node host.** The k3d cluster runs on one machine, so node-level failures are not covered by the replicas.
- **Grafana.** One replica with no persistent volume and no provisioned dashboards: anything created in the UI is lost when the pod restarts. It is served over HTTPS with a certificate from the private CA, is not published through the Ingress (port-forward only), and the admin password is the one in the `.env`.
- **Jaeger and Loki.** One replica each. Jaeger keeps traces in memory, so they are lost when its pod restarts. Loki keeps 7 days of logs in its volume. The services' OTLP traffic is plain HTTP (credentials are masked before export).

---

## 14. CI/CD

CI tests every pull request and every push to `main`. CD publishes the images, deploys them to a temporary k3d cluster, and runs `tests/run-all.sh --postman`. See [`docs/ci-cd-pipelines.md`](../../docs/ci-cd-pipelines.md).

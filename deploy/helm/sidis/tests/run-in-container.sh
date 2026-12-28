#!/usr/bin/env bash
# Corre os testes dentro de um container ligado à rede do k3d.
# Uso: ./run-in-container.sh [comando...]      (omissão: ./run-all.sh)
#   ./run-in-container.sh ./run-all.sh --resilience
#   ./run-in-container.sh ./reset-data.sh -y
#   VALUES_FILE= CANARY_TOTAL=4 ./run-in-container.sh ./test-canary.sh
set -euo pipefail

CLUSTER="${CLUSTER:-sidis-local}"
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
NET="k3d-$CLUSTER"
LB="$NET-serverlb"
IMAGE="${TEST_IMAGE:-sidis-tests}"

docker info >/dev/null 2>&1 || { echo "Docker não está acessível (docker ps)"; exit 2; }
docker inspect "$LB" >/dev/null 2>&1 || { echo "Cluster '$CLUSTER' não encontrado (container $LB)"; exit 2; }

docker build -q -t "$IMAGE" - < "$HERE/Dockerfile" >/dev/null

KUBECFG="$(mktemp)"
trap 'rm -f "$KUBECFG"' EXIT
kubectl config view --raw --minify --flatten --context "$NET" > "$KUBECFG"
CNAME="$(kubectl --kubeconfig "$KUBECFG" config view -o jsonpath='{.clusters[0].name}')"
kubectl --kubeconfig "$KUBECFG" config set-cluster "$CNAME" \
  --server="https://$LB:6443" --insecure-skip-tls-verify=true >/dev/null

# Ingress: IP do load balancer na rede do cluster (porta 443; a 8443 é só do host)
LB_IP="$(docker inspect -f "{{(index .NetworkSettings.Networks \"$NET\").IPAddress}}" "$LB")"

mkdir -p "$HOME/.m2"
TTY=(-t); [ -t 0 ] && TTY=(-it)

# Variáveis dos testes, propagadas se estiverem definidas (mesmo vazias)
ENVS=()
for v in NS EXPECTED_REPLICAS FLIGHT_REPLICAS SCRAPE_WAIT \
         CANARY_TOTAL CANARY_STEPS SOAK HELM_TIMEOUT VALUES_FILE STABLE_TAG NEW_TAG SMOKE_PATHS \
         LOAD_SECONDS COOLDOWN_SECONDS PARTICIPANT OUTAGE_SECONDS BURST OUT_DIR \
         AISAFE_ADMIN_PASSWORD AISAFE_PLANNER_PASSWORD AISAFE_ENGINEER_PASSWORD AISAFE_AUDITOR_PASSWORD; do
  [ -n "${!v+x}" ] && ENVS+=(-e "$v=${!v}")
done

docker run --rm "${TTY[@]}" --network "$NET" \
  --user "$(id -u):$(id -g)" -e HOME=/tmp \
  -e KUBECONFIG=/tmp/kubeconfig \
  -e INGRESS_IP="$LB_IP" -e INGRESS_PORT=443 \
  --add-host keycloak:127.0.0.1 \
  ${ENVS[@]+"${ENVS[@]}"} \
  -v "$KUBECFG":/tmp/kubeconfig:ro \
  -v "$REPO":/repo \
  -v "$HOME/.m2":/tmp/.m2 \
  "$IMAGE" "${@:-./run-all.sh}"
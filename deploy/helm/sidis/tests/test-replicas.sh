#!/usr/bin/env bash
# Réplicas, distribuição nos nós, registo no Eureka e distribuição de carga entre os pods.
#
# Uso:
#   ./test-replicas.sh
#   EXPECTED_REPLICAS=1 ./test-replicas.sh

set -u

source "$(dirname "$0")/lib.sh"
trap stop_forwards EXIT

require_cluster

BUSINESS="aircraft-service airport-service flight-service maintenance-service route-service"
SERVICES="$BUSINESS api-gateway"

SELECTOR="app in ($(echo "$SERVICES" | tr ' ' ','))"

# flight-service tem mais pods devido ao canary.
# Ambiente completo: 4; ambiente local: 3.
FLIGHT_REPLICAS="${FLIGHT_REPLICAS:-$([ "$EXPECTED_REPLICAS" = "1" ] && echo 3 || echo 4)}"
# Devolve o mínimo de réplicas configurado no HPA.
# Se não existir HPA, usa EXPECTED_REPLICAS.
hpa_min_replicas() {
    local deployment="$1"
    local minimum

    minimum=$(kubectl -n "$NS" get hpa "$deployment" \
        -o jsonpath='{.spec.minReplicas}' 2>/dev/null || true)

    echo "${minimum:-$EXPECTED_REPLICAS}"
}

# Réplicas mínimas esperadas por deployment.
expected_for() {
    case "$1" in
        flight-service)
            echo "$FLIGHT_REPLICAS"
            ;;
        maintenance-service|api-gateway)
            hpa_min_replicas "$1"
            ;;
        *)
            echo "$EXPECTED_REPLICAS"
            ;;
    esac
}

echo "1) Réplicas prontas"
echo "   Esperado: $EXPECTED_REPLICAS por deployment"
echo "   flight-service: $FLIGHT_REPLICAS"
echo "   maintenance-service e api-gateway: mínimo do HPA"
echo

for d in $SERVICES; do
    ready=$(kubectl -n "$NS" get deploy "$d" \
        -o jsonpath='{.status.readyReplicas}' 2>/dev/null || true)

    expected=$(expected_for "$d")

    check_min "$d" "$expected" "${ready:-0}"
done

echo
echo "2) Pods e nós"

kubectl -n "$NS" get pods -l "$SELECTOR" \
    -o custom-columns=POD:.metadata.name,ESTADO:.status.phase,NO:.spec.nodeName \
    | sed 's/^/   /'

start_forwards discovery-node1:8761 keycloak:8180 api-gateway:7979 prometheus:9090

echo
echo "3) Instâncias registadas no Eureka"

declare -A COUNT

while read -r name n; do
    [ -n "${name:-}" ] && COUNT["$name"]="$n"
done < <(
    curl -fsS --max-time 20 \
        -H "Accept: application/json" \
        http://localhost:8761/eureka/apps |
    python3 -c '
import sys
import json

try:
    data = json.load(sys.stdin)
    applications = data["applications"]["application"]

    if isinstance(applications, dict):
        applications = [applications]

    for app in applications:
        instances = app.get("instance", [])
        if isinstance(instances, dict):
            instances = [instances]

        print(app["name"], len(instances))

except Exception as exc:
    print(f"Erro ao interpretar resposta do Eureka: {exc}", file=sys.stderr)
    sys.exit(1)
'
)

for d in $BUSINESS; do
    name=$(echo "$d" | tr '[:lower:]' '[:upper:]')
    expected=$(expected_for "$d")

    check_min "$name" "$expected" "${COUNT[$name]:-0}"
done

check_min "APIGATEWAY" \
    "$(expected_for api-gateway)" \
    "${COUNT[APIGATEWAY]:-0}"

echo
echo "4) Distribuição de carga do aircraft-service (40 pedidos pelo gateway)"

TOKEN=$(get_token planner "$AISAFE_PLANNER_PASSWORD")

if [ -z "$TOKEN" ]; then
    fail "token do planner"
    summary
    exit 1
fi

Q='sum by (pod) (http_server_requests_seconds_count{app="aircraft-service",uri!~"/actuator.*"})'

BEFORE=$(prom_snapshot "$Q" pod)

SUCCESS=0
FAILURES=0

for i in $(seq 1 40); do
    CODE=$(http_code \
        -H "Authorization: Bearer $TOKEN" \
        https://localhost:7979/api/hangar/aircraft)

    if [ "$CODE" = "200" ]; then
        SUCCESS=$((SUCCESS + 1))
    else
        FAILURES=$((FAILURES + 1))
    fi
done

echo "   Respostas HTTP 200: $SUCCESS/40"

if [ "$FAILURES" -gt 0 ]; then
    echo "   Respostas não-200: $FAILURES"
    fail "pedidos HTTP através do gateway"
fi

echo "   A aguardar $SCRAPE_WAIT s pelo Prometheus..."
sleep "$SCRAPE_WAIT"

AFTER=$(prom_snapshot "$Q" pod)
DELTA=$(snapshot_delta "$BEFORE" "$AFTER")

echo
echo "   Pedidos recebidos por pod:"

PODS=$(kubectl -n "$NS" get pods \
    -l app=aircraft-service \
    -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}')

for p in $PODS; do
    RECEIVED=$(delta_of "$DELTA" "$p")
    check_min "pod $p recebeu pedidos" 5 "${RECEIVED:-0}"
done

summary

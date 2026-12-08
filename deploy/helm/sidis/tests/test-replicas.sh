#!/usr/bin/env bash
# Réplicas, distribuição nos nós, registo no Eureka e distribuição de carga entre os pods.
# Uso: ./test-replicas.sh                       (ambiente completo: 2 réplicas por serviço)
#      EXPECTED_REPLICAS=1 ./test-replicas.sh   (com values-local.yaml)
set -u
source "$(dirname "$0")/lib.sh"
trap stop_forwards EXIT
require_cluster

BUSINESS="aircraft-service airport-service flight-service maintenance-service route-service"
SERVICES="$BUSINESS api-gateway api-gateway-2"
SELECTOR="app in ($(echo $SERVICES | tr ' ' ','))"

echo "1) Réplicas prontas (esperado $EXPECTED_REPLICAS por deployment)"
for d in $SERVICES; do
  ready=$(kubectl -n "$NS" get deploy "$d" -o jsonpath='{.status.readyReplicas}' 2>/dev/null)
  check "$d" "$EXPECTED_REPLICAS" "${ready:-0}"
done

echo
echo "2) Pods e nós"
kubectl -n "$NS" get pods -l "$SELECTOR" \
  -o custom-columns=POD:.metadata.name,ESTADO:.status.phase,NO:.spec.nodeName | sed 's/^/   /'

start_forwards discovery-node1:8761 keycloak:8180 api-gateway:7979 prometheus:9090

echo
echo "3) Instâncias registadas no Eureka"
declare -A COUNT
while read -r name n; do
  COUNT[$name]=$n
done < <(curl -s --max-time 20 -H "Accept: application/json" http://localhost:8761/eureka/apps | python3 -c '
import sys, json
try:
    for a in json.load(sys.stdin)["applications"]["application"]:
        inst = a["instance"] if isinstance(a["instance"], list) else [a["instance"]]
        print(a["name"], len(inst))
except Exception:
    pass
')
for d in $BUSINESS; do
  name=$(echo "$d" | tr '[:lower:]' '[:upper:]')
  check "$name" "$EXPECTED_REPLICAS" "${COUNT[$name]:-0}"
done
check "APIGATEWAY (os dois gateways)" "$((EXPECTED_REPLICAS * 2))" "${COUNT[APIGATEWAY]:-0}"

echo
echo "4) Distribuição de carga do aircraft-service (40 pedidos pelo gateway)"
TOKEN=$(get_token planner "$AISAFE_PLANNER_PASSWORD")
if [ -z "$TOKEN" ]; then fail "token do planner"; summary; exit 1; fi

Q='sum by (pod) (http_server_requests_seconds_count{app="aircraft-service",uri!~"/actuator.*"})'
BEFORE=$(prom_snapshot "$Q" pod)
for i in $(seq 1 40); do
  http_code -H "Authorization: Bearer $TOKEN" https://localhost:7979/api/hangar/aircraft >/dev/null
done
echo "   a aguardar $SCRAPE_WAIT s pelo Prometheus..."
sleep "$SCRAPE_WAIT"
AFTER=$(prom_snapshot "$Q" pod)
DELTA=$(snapshot_delta "$BEFORE" "$AFTER")

for p in $(kubectl -n "$NS" get pods -l app=aircraft-service -o jsonpath='{.items[*].metadata.name}'); do
  check_min "pod $p recebeu pedidos" 5 "$(delta_of "$DELTA" "$p")"
done

summary
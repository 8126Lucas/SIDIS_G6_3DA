#!/usr/bin/env bash
# Testa as três entradas do Ingress (TLS passthrough) e o equilíbrio entre os dois gateways.
# Pré-requisitos: porta 8443 mapeada no k3d e ingress.enabled=true no chart.
# O equilíbrio mede o AUMENTO dos contadores do Prometheus durante o teste (não o valor acumulado).
# Uso: ./test-ingress.sh
set -u
source "$(dirname "$0")/lib.sh"
trap stop_forwards EXIT
require_cluster

PORT="${INGRESS_PORT:-8443}"
HOST1="${INGRESS_HOST1:-gateway1.localhost}"
HOST2="${INGRESS_HOST2:-gateway2.localhost}"
API=/api/hangar/aircraft
N=30

start_forwards keycloak:8180 prometheus:9090

TOKEN=$(get_token planner "$AISAFE_PLANNER_PASSWORD")
if [ -z "$TOKEN" ]; then echo "Sem token do Keycloak"; exit 1; fi

# call <host> [token]  ->  código HTTP pela porta do Ingress
call() {
  local auth=()
  [ -n "${2:-}" ] && auth=(-H "Authorization: Bearer $2")
  http_code --resolve "$1:$PORT:${INGRESS_IP:-127.0.0.1}" ${auth[@]+"${auth[@]}"} "https://$1:$PORT$API"
}

if [ "$(call localhost)" = "000" ]; then
  echo "Sem resposta em https://localhost:$PORT"
  echo "  - porta não mapeada: k3d cluster edit sidis-local --port-add \"$PORT:443@loadbalancer\""
  echo "  - Traefik ou IngressRouteTCP em falta: kubectl -n $NS get ingressroutetcp"
  exit 1
fi

echo "1) Sem token (esperado 401 nas três entradas)"
check "entrada balanceada (localhost)" 401 "$(call localhost)"
check "gateway 1 ($HOST1)" 401 "$(call "$HOST1")"
check "gateway 2 ($HOST2)" 401 "$(call "$HOST2")"

echo
echo "2) Com token do planner (esperado 200 nas três entradas)"
check "entrada balanceada (localhost)" 200 "$(call localhost "$TOKEN")"
check "gateway 1 ($HOST1)" 200 "$(call "$HOST1" "$TOKEN")"
check "gateway 2 ($HOST2)" 200 "$(call "$HOST2" "$TOKEN")"

echo
echo "3) Equilíbrio da entrada balanceada ($N pedidos)"
echo "   a aguardar $SCRAPE_WAIT s para o Prometheus registar o tráfego anterior..."
sleep "$SCRAPE_WAIT"
Q='sum by (app) (http_server_requests_seconds_count{app=~"api-gateway.*",uri!~"/actuator.*"})'
BEFORE=$(prom_snapshot "$Q" app)
for i in $(seq 1 "$N"); do call localhost "$TOKEN" >/dev/null; done
echo "   a aguardar $SCRAPE_WAIT s pelo Prometheus..."
sleep "$SCRAPE_WAIT"
AFTER=$(prom_snapshot "$Q" app)
DELTA=$(snapshot_delta "$BEFORE" "$AFTER")
echo "   pedidos recebidos durante o teste:"
echo "$DELTA" | sed 's/^/     /'
check_min "api-gateway recebeu pedidos" 10 "$(delta_of "$DELTA" api-gateway)"
check_min "api-gateway-2 recebeu pedidos" 10 "$(delta_of "$DELTA" api-gateway-2)"

summary
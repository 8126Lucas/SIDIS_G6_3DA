#!/usr/bin/env bash
# =====================================================================================
# Testa a entrada única do Ingress (TLS passthrough) e o balanceamento
# entre as réplicas do API Gateway.
#
# Pré-requisitos:
# - Porta 8443 mapeada no k3d.
# - ingress.enabled=true no chart.
# - Prometheus a recolher métricas dos Pods do api-gateway.
#
# O equilíbrio mede o AUMENTO dos contadores do Prometheus durante o teste,
# e não os valores acumulados.
#
# Uso:
#   bash deploy/helm/sidis/tests/test-ingress.sh
# =====================================================================================

set -u
source "$(dirname "$0")/lib.sh"
trap stop_forwards EXIT
require_cluster
PORT="${INGRESS_PORT:-8443}"
HOST="${INGRESS_HOST:-gateway.localhost}"
API="/api/hangar/aircraft"
N=30
NAMESPACE="${K8S_NAMESPACE:-sidis}"

start_forwards keycloak:8180 prometheus:9090

TOKEN=$(get_token planner "$AISAFE_PLANNER_PASSWORD")
if [ -z "$TOKEN" ]; then
  echo "ERRO: não foi possível obter token do Keycloak."
  exit 1
fi

# call [token] -> código HTTP pela porta do Ingress
call() {
  local auth=()
  if [ -n "${1:-}" ]; then
    auth=(-H "Authorization: Bearer $1")
  fi
  http_code \
    --resolve "$HOST:$PORT:${INGRESS_IP:-127.0.0.1}" \
    "${auth[@]+"${auth[@]}"}" \
    "https://$HOST:$PORT$API"
}

if [ "$(call)" = "000" ]; then
  echo "ERRO: sem resposta em https://$HOST:$PORT"
  echo
  echo "Verifica:"
  echo "  - Porta mapeada no k3d:"
  echo "    k3d cluster edit sidis-local --port-add \"$PORT:443@loadbalancer\""
  echo
  echo "  - IngressRouteTCP:"
  echo "    kubectl -n $NAMESPACE get ingressroutetcp"
  echo
  echo "  - Service do gateway:"
  echo "    kubectl -n $NAMESPACE get svc api-gateway"
  exit 1
fi

echo
echo "1) Sem token (esperado 401)"
check "Ingress gateway sem token" 401 "$(call)"

echo
echo "2) Com token do planner (esperado 200)"
check "Ingress gateway com token do planner" 200 "$(call "$TOKEN")"

echo
echo "3) Verificação das réplicas do API Gateway"

READY=$(
  kubectl -n "$NAMESPACE" get deployment api-gateway \
    -o jsonpath='{.status.readyReplicas}' 2>/dev/null || echo 0
)

READY="${READY:-0}"
DESIRED=$(
  kubectl -n "$NAMESPACE" get deployment api-gateway \
    -o jsonpath='{.spec.replicas}' 2>/dev/null || echo 0
)

DESIRED="${DESIRED:-0}"

if [ "$READY" -ge 2 ]; then
  ok "pelo menos 2 réplicas Ready ($READY/$DESIRED)"
else
  fail "pelo menos 2 réplicas Ready ($READY/$DESIRED)"
fi

echo
echo "4) Balanceamento entre réplicas ($N pedidos)"
echo "   A aguardar $SCRAPE_WAIT s para o Prometheus registar o tráfego anterior..."
sleep "$SCRAPE_WAIT"

# Identifica cada réplica pelo label pod.
Q='sum by (pod) (http_server_requests_seconds_count{app="api-gateway",uri!~"/actuator.*"})'

BEFORE=$(prom_snapshot "$Q" pod)
for i in $(seq 1 "$N"); do
  CODE=$(call "$TOKEN")
  if [ "$CODE" != "200" ]; then
    echo "   Pedido $i falhou (HTTP $CODE)"
  fi
done

echo "   A aguardar $SCRAPE_WAIT s pelo Prometheus..."
sleep "$SCRAPE_WAIT"

AFTER=$(prom_snapshot "$Q" pod)
DELTA=$(snapshot_delta "$BEFORE" "$AFTER")

echo
echo "   Pedidos recebidos por Pod durante o teste:"
echo "$DELTA" | sed 's/^/     /'

PODS_WITH_TRAFFIC=$(
  echo "$DELTA" | awk '
    NF >= 2 && $NF + 0 > 0 {
      count++
    }
    END {
      print count + 0
    }
  '
)

if [ "$PODS_WITH_TRAFFIC" -ge 2 ]; then
  ok "pedidos distribuídos por pelo menos 2 réplicas ($PODS_WITH_TRAFFIC)"
else
  fail "pedidos distribuídos por pelo menos 2 réplicas ($PODS_WITH_TRAFFIC)"
fi

echo
summary

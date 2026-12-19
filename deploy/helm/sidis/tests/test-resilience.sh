#!/usr/bin/env bash
# Resiliência: apaga um pod do aircraft-service e verifica que o serviço continua a responder
# pelo gateway através da outra réplica e que o Deployment recupera as 2 réplicas.
# Durante alguns segundos podem ocorrer erros (o gateway ainda guarda o IP do pod apagado).
# Uso: ./test-resilience.sh
set -u
source "$(dirname "$0")/lib.sh"
trap stop_forwards EXIT
require_cluster

ready=$(kubectl -n "$NS" get deploy aircraft-service -o jsonpath='{.status.readyReplicas}' 2>/dev/null)
if [ "${ready:-0}" -lt 2 ]; then
  echo "O aircraft-service precisa de 2 réplicas prontas (tem ${ready:-0})."
  echo "Instala o ambiente completo: helm upgrade sidis deploy/helm/sidis -n $NS"
  exit 2
fi

start_forwards keycloak:8180 api-gateway:7979
TOKEN=$(get_token planner "$AISAFE_PLANNER_PASSWORD")
if [ -z "$TOKEN" ]; then echo "Sem token do Keycloak"; exit 1; fi

POD=$(kubectl -n "$NS" get pod -l app=aircraft-service -o name | head -1)
echo "A apagar $POD e a chamar o serviço durante 60 s (um pedido a cada 2 s)"
kubectl -n "$NS" delete "$POD" --wait=false >/dev/null

CODES=()
for i in $(seq 1 30); do
  CODES+=("$(http_code -H "Authorization: Bearer $TOKEN" https://localhost:7979/api/hangar/aircraft)")
  sleep 2
done
echo "   códigos: ${CODES[*]}"

TOTAL_OK=$(printf '%s\n' "${CODES[@]}" | grep -c '^200$')
LAST_OK=$(printf '%s\n' "${CODES[@]: -10}" | grep -c '^200$')

echo
echo "Resultados"
check_min "pedidos com 200 (pelo menos metade)" 15 "$TOTAL_OK"
check "últimos 10 pedidos todos com 200" 10 "$LAST_OK"

kubectl -n "$NS" rollout status deploy/aircraft-service --timeout=300s >/dev/null 2>&1
ready=$(kubectl -n "$NS" get deploy aircraft-service -o jsonpath='{.status.readyReplicas}' 2>/dev/null)
check "réplicas do aircraft-service recuperadas" 2 "${ready:-0}"

summary
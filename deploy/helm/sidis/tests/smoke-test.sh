#!/usr/bin/env bash
# Teste rápido: Keycloak (SSO) + API Gateway + autorização por papéis.
# Uso: ./smoke-test.sh [password-do-planner]
set -u
NS=sidis
PLANNER_PASS="${1:-planner123}"

pkill -f "kubectl.*port-forward" 2>/dev/null
sleep 1
kubectl -n $NS port-forward svc/keycloak 8180:8180 >/tmp/pf-keycloak.log 2>&1 &
kubectl -n $NS port-forward svc/api-gateway 7979:7979 >/tmp/pf-gateway.log 2>&1 &
trap 'pkill -f "kubectl.*port-forward" 2>/dev/null' EXIT
sleep 4

echo "1) Keycloak (realm aisafe) responde (esperado 200):"
curl -s -o /dev/null -w "   %{http_code}\n" http://localhost:8180/realms/aisafe/.well-known/openid-configuration

echo "2) Token do utilizador planner:"
TOKEN=$(curl -s -X POST http://localhost:8180/realms/aisafe/protocol/openid-connect/token \
  -d grant_type=password -d client_id=aisafe-web -d username=planner -d password="$PLANNER_PASS" \
  | python3 -c 'import sys,json; print(json.load(sys.stdin).get("access_token",""))')
if [ -z "$TOKEN" ]; then echo "   FALHOU: sem token"; exit 1; fi
echo "   OK (${#TOKEN} caracteres)"

echo "3) Gateway sem token (esperado 401):"
curl -sk -o /dev/null -w "   %{http_code}\n" https://localhost:7979/api/hangar/aircraft

echo "4) Gateway com token do planner (esperado 200):"
curl -sk -o /dev/null -w "   %{http_code}\n" -H "Authorization: Bearer $TOKEN" https://localhost:7979/api/hangar/aircraft

echo "5) Planner num endpoint só de ADMIN/AUDITOR (esperado 403):"
curl -sk -o /dev/null -w "   %{http_code}\n" -H "Authorization: Bearer $TOKEN" https://localhost:7979/api/hangar/analytics/fuel-efficiency

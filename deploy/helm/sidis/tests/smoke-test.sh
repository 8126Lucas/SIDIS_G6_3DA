#!/usr/bin/env bash
# Teste base do deploy: Keycloak (SSO) + API Gateway + autorização por papéis.
set -u
source "$(dirname "$0")/lib.sh"
trap stop_forwards EXIT
require_cluster

PLANNER_PASS="${1:-$AISAFE_PLANNER_PASSWORD}"
GATEWAY=https://localhost:7979

start_forwards keycloak:8180 api-gateway:7979

echo "Smoke test: Keycloak + gateway + papéis"
check "Keycloak responde (realm aisafe)" 200 \
  "$(http_code http://localhost:8180/realms/aisafe/.well-known/openid-configuration)"

TOKEN=$(get_token planner "$PLANNER_PASS")
if [ -n "$TOKEN" ]; then ok "token do utilizador planner emitido"; else fail "token do utilizador planner emitido"; fi

check "gateway sem token" 401 "$(http_code "$GATEWAY/api/hangar/aircraft")"
check "gateway com token do planner" 200 \
  "$(http_code -H "Authorization: Bearer $TOKEN" "$GATEWAY/api/hangar/aircraft")"
check "planner num endpoint só de ADMIN/AUDITOR" 403 \
  "$(http_code -H "Authorization: Bearer $TOKEN" "$GATEWAY/api/hangar/analytics/fuel-efficiency")"

summary
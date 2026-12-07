#!/usr/bin/env bash
NS=sidis
cd "$(dirname "$0")/../../../.." || exit 1

pkill -f "kubectl.*port-forward" 2>/dev/null; sleep 1
trap 'pkill -f "kubectl.*port-forward" 2>/dev/null' EXIT
kubectl -n $NS port-forward svc/keycloak 8180:8180 >/dev/null 2>&1 &
kubectl -n $NS port-forward svc/api-gateway 7979:7979 >/dev/null 2>&1 &
kubectl -n $NS port-forward svc/discovery-node1 8761:8761 >/dev/null 2>&1 &
sleep 5

npx --yes newman run "docs/postman/SIDIS HTTP Tests.postman_collection.json" --insecure \
  --env-var "adminPassword=${AISAFE_ADMIN_PASSWORD:-admin123}" \
  --env-var "plannerPassword=${AISAFE_PLANNER_PASSWORD:-planner123}" \
  --env-var "engineerPassword=${AISAFE_ENGINEER_PASSWORD:-engineer123}" \
  --env-var "auditorPassword=${AISAFE_AUDITOR_PASSWORD:-auditor123}"

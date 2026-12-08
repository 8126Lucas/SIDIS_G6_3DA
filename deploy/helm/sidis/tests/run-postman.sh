#!/usr/bin/env bash
# Corre a coleção Postman (Newman) contra o cluster, com as mesmas flags do CI.
# A coleção cria dados: uma segunda execução sobre as mesmas bases de dados pode falhar por duplicados.
# Para recomeçar de bases vazias: helm uninstall sidis -n sidis && kubectl -n sidis delete pvc --all
# Uso: ./run-postman.sh
set -u
source "$(dirname "$0")/lib.sh"
trap stop_forwards EXIT
require_cluster

cd "$REPO_ROOT" || exit 1
if ! command -v npx >/dev/null 2>&1; then
  echo "Falta o Node.js (npx). Instala com: sudo apt install nodejs npm"
  exit 2
fi

start_forwards keycloak:8180 api-gateway:7979 discovery-node1:8761

npx --yes newman run "docs/postman/SIDIS HTTP Tests.postman_collection.json" --insecure \
  --env-var "adminPassword=$AISAFE_ADMIN_PASSWORD" \
  --env-var "plannerPassword=$AISAFE_PLANNER_PASSWORD" \
  --env-var "engineerPassword=$AISAFE_ENGINEER_PASSWORD" \
  --env-var "auditorPassword=$AISAFE_AUDITOR_PASSWORD"
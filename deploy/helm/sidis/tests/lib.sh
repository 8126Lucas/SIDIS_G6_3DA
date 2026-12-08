#!/usr/bin/env bash
# Funções comuns aos testes do deploy. Carregada com
#   source "$(dirname "$0")/lib.sh"

NS="${NS:-sidis}"
TESTS_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$TESTS_DIR/../../../.." && pwd)"

# Valores de desenvolvimento do values.yaml (podem ser substituídos por variáveis de ambiente)
export AISAFE_ADMIN_PASSWORD="${AISAFE_ADMIN_PASSWORD:-admin123}"
export AISAFE_PLANNER_PASSWORD="${AISAFE_PLANNER_PASSWORD:-planner123}"
export AISAFE_ENGINEER_PASSWORD="${AISAFE_ENGINEER_PASSWORD:-engineer123}"
export AISAFE_AUDITOR_PASSWORD="${AISAFE_AUDITOR_PASSWORD:-auditor123}"
export AIRCRAFT_SERVICE_CLIENT_SECRET="${AIRCRAFT_SERVICE_CLIENT_SECRET:-dev-aircraft-secret}"
export AIRPORT_SERVICE_CLIENT_SECRET="${AIRPORT_SERVICE_CLIENT_SECRET:-dev-airport-secret}"
export FLIGHT_SERVICE_CLIENT_SECRET="${FLIGHT_SERVICE_CLIENT_SECRET:-dev-flight-secret}"
export MAINTENANCE_SERVICE_CLIENT_SECRET="${MAINTENANCE_SERVICE_CLIENT_SECRET:-dev-maintenance-secret}"
export ROUTE_SERVICE_CLIENT_SECRET="${ROUTE_SERVICE_CLIENT_SECRET:-dev-route-secret}"

# Réplicas esperadas por serviço (2 no ambiente completo; 1 com values-local.yaml)
EXPECTED_REPLICAS="${EXPECTED_REPLICAS:-2}"
# Segundos a esperar para o Prometheus (scrape de 15 s) registar o tráfego
SCRAPE_WAIT="${SCRAPE_WAIT:-20}"

PASS_COUNT=0
FAIL_COUNT=0

ok()   { echo "   OK     $1"; PASS_COUNT=$((PASS_COUNT + 1)); }
fail() { echo "   FALHA  $1"; FAIL_COUNT=$((FAIL_COUNT + 1)); }

# check <descrição> <esperado> <obtido>
check() {
  if [ "$2" = "$3" ]; then ok "$1 ($3)"; else fail "$1 (esperado $2, obtido $3)"; fi
}

# check_min <descrição> <mínimo> <valor>
check_min() {
  if [ "${3:-0}" -ge "$2" ] 2>/dev/null; then
    ok "$1 (${3}, mínimo $2)"
  else
    fail "$1 (${3:-0}, mínimo $2)"
  fi
}

# Termina com código 0 só se não houve falhas
summary() {
  echo
  echo "Resultado: $PASS_COUNT OK, $FAIL_COUNT falhas"
  [ "$FAIL_COUNT" -eq 0 ]
}

# http_code <argumentos do curl...> -> imprime só o código HTTP
http_code() {
  curl -sk -o /dev/null -w "%{http_code}" --max-time 20 "$@"
}

require_cluster() {
  if ! kubectl -n "$NS" get deploy >/dev/null 2>&1; then
    echo "Não consigo falar com o namespace '$NS'. Contexto atual: $(kubectl config current-context 2>/dev/null)"
    exit 2
  fi
}

stop_forwards() {
  pkill -f "kubectl.*port-forward" 2>/dev/null || true
}

# start_forwards <serviço:porta> ...  (a porta local é igual à do serviço)
start_forwards() {
  stop_forwards
  sleep 1
  local spec
  for spec in "$@"; do
    kubectl -n "$NS" port-forward "svc/${spec%%:*}" "${spec##*:}:${spec##*:}" >/dev/null 2>&1 &
  done
  sleep 5
}

# get_token <utilizador> <password>  (Keycloak em localhost:8180)
get_token() {
  curl -s --max-time 20 -X POST http://localhost:8180/realms/aisafe/protocol/openid-connect/token \
    -d grant_type=password -d client_id=aisafe-web -d "username=$1" -d "password=$2" 2>/dev/null \
    | python3 -c '
import sys, json
try:
    print(json.load(sys.stdin).get("access_token", ""))
except Exception:
    print("")
'
}

# prom_snapshot <query> <etiqueta>  ->  linhas "<valor da etiqueta> <valor da métrica>"
# (Prometheus em localhost:9090)
prom_snapshot() {
  curl -s --max-time 20 http://localhost:9090/api/v1/query --data-urlencode "query=$1" 2>/dev/null \
    | python3 -c '
import sys, json
label = sys.argv[1]
try:
    for x in json.load(sys.stdin)["data"]["result"]:
        print(x["metric"].get(label, "?"), x["value"][1])
except Exception:
    pass
' "$2"
}

# snapshot_delta "<antes>" "<depois>"  ->  linhas "<etiqueta> <aumento>"
snapshot_delta() {
  python3 -c '
import sys
def parse(t):
    d = {}
    for line in t.strip().splitlines():
        k, v = line.rsplit(" ", 1)
        d[k] = float(v)
    return d
a, b = parse(sys.argv[1]), parse(sys.argv[2])
for k in sorted(b):
    print(k, int(b[k] - a.get(k, 0)))
' "$1" "$2"
}

# delta_of "<linhas de snapshot_delta>" <etiqueta>  ->  aumento (vazio se não existir)
delta_of() {
  printf '%s\n' "$1" | awk -v k="$2" '$1 == k { print $2 }'
}
#!/usr/bin/env bash
# Funções comuns aos testes do deploy.
# Carrega as variáveis do .env na raiz do repositório.

NS="${NS:-sidis}"
TESTS_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$TESTS_DIR/../../../.." && pwd)"
ENV_FILE="$REPO_ROOT/.env"

# Variáveis que podem ser definidas externamente.
# Estas têm prioridade sobre os valores do .env.
_ENV_OVERRIDE_NAMES=(
  AISAFE_ADMIN_PASSWORD
  AISAFE_PLANNER_PASSWORD
  AISAFE_ENGINEER_PASSWORD
  AISAFE_AUDITOR_PASSWORD
  AIRCRAFT_SERVICE_CLIENT_SECRET
  AIRPORT_SERVICE_CLIENT_SECRET
  FLIGHT_SERVICE_CLIENT_SECRET
  MAINTENANCE_SERVICE_CLIENT_SECRET
  ROUTE_SERVICE_CLIENT_SECRET
)

declare -A _ENV_OVERRIDES=()
for _var in "${_ENV_OVERRIDE_NAMES[@]}"; do
  if [[ ${!_var+x} ]]; then
    _ENV_OVERRIDES["$_var"]="${!_var}"
  fi
done

# Carregar .env
if [[ ! -f "$ENV_FILE" ]]; then
  echo "ERRO: Não foi encontrado o ficheiro .env em: $ENV_FILE" >&2
  return 1 2>/dev/null || exit 1
fi


# O smoke-test.sh usa set -u; desativá-lo temporariamente
# para permitir carregar variáveis opcionais do .env.
_ENV_NOUNSET=0
case $- in
  *u*) _ENV_NOUNSET=1; set +u ;;
esac

set -a
source <(sed 's/\r$//' "$ENV_FILE")
set +a

if [[ "$_ENV_NOUNSET" -eq 1 ]]; then
  set -u
fi

# Restaurar as variáveis que já estavam definidas no ambiente
for _var in "${!_ENV_OVERRIDES[@]}"; do
  printf -v "$_var" '%s' "${_ENV_OVERRIDES[$_var]}"
  export "$_var"
done

unset _ENV_OVERRIDE_NAMES _ENV_OVERRIDES _ENV_NOUNSET _var

# Verificar variáveis necessárias aos testes de autenticação
for _var in AISAFE_ADMIN_PASSWORD AISAFE_PLANNER_PASSWORD \
            AISAFE_ENGINEER_PASSWORD AISAFE_AUDITOR_PASSWORD; do
  if [[ -z "${!_var:-}" ]]; then
    echo "ERRO: A variável $_var não está definida no .env nem no ambiente." >&2
    return 1 2>/dev/null || exit 1
  fi
done
unset _var

# Réplicas esperadas por serviço
EXPECTED_REPLICAS="${EXPECTED_REPLICAS:-2}"

# Segundos a esperar para o Prometheus registar o tráfego
SCRAPE_WAIT="${SCRAPE_WAIT:-20}"

PASS_COUNT=0
FAIL_COUNT=0

ok() {
  echo "   OK     $1"
  PASS_COUNT=$((PASS_COUNT + 1))
}

fail() {
  echo "   FALHA  $1"
  FAIL_COUNT=$((FAIL_COUNT + 1))
}

# check <descrição> <esperado> <obtido>
check() {
  if [ "$2" = "$3" ]; then
    ok "$1 ($3)"
  else
    fail "$1 (esperado $2, obtido $3)"
  fi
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

# http_code <argumentos do curl...>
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

# start_forwards <serviço:porta> ...
start_forwards() {
  stop_forwards
  sleep 1

  local spec
  for spec in "$@"; do
    kubectl -n "$NS" port-forward \
      "svc/${spec%%:*}" \
      "${spec##*:}:${spec##*:}" >/dev/null 2>&1 &
  done

  sleep 5
}

# get_token <utilizador> <password>
# Keycloak em localhost:8180
get_token() {
  curl -s --max-time 20 \
    -X POST \
    http://localhost:8180/realms/aisafe/protocol/openid-connect/token \
    -d grant_type=password \
    -d client_id=aisafe-web \
    -d "username=$1" \
    -d "password=$2" 2>/dev/null |
    python3 -c '
import sys, json
try:
    print(json.load(sys.stdin).get("access_token", ""))
except Exception:
    print("")
'
}

# prom_snapshot <query> <etiqueta>
# Imprime "<valor da etiqueta> <valor>" por série. Em caso de erro escreve a causa em stderr
# e devolve 1, em vez de falhar em silêncio.
prom_snapshot() {
  local ca="$REPO_ROOT/pki/out/ca/ca.crt" out

  if [ ! -f "$ca" ]; then
    echo "ERRO prom_snapshot: falta $ca (correr: bash pki/generate-certs.sh)" >&2
    return 1
  fi

  out=$(curl -sS --fail --cacert "$ca" --max-time 20 \
    https://localhost:9090/api/v1/query \
    --data-urlencode "query=$1") || {
    echo "ERRO prom_snapshot: pedido a https://localhost:9090 falhou (port-forward ativo? CA/certificado válidos?)" >&2
    return 1
  }

  printf '%s' "$out" | python3 -c '
import sys, json

label = sys.argv[1]

def fail(msg):
    sys.stderr.write("ERRO prom_snapshot: " + msg + "\n")
    sys.exit(1)

try:
    data = json.load(sys.stdin)
except Exception as exc:
    fail("resposta não é JSON válido (" + str(exc) + ")")

if data.get("status") != "success":
    fail("Prometheus devolveu " + str(data.get("status")) + ": " + str(data.get("error", "?")))

result = data.get("data", {}).get("result", [])
if not result:
    fail("a query não devolveu séries (o Prometheus já recolheu métricas destes pods?)")

for x in result:
    print(x["metric"].get(label, "?"), x["value"][1])
' "$2"
}

# snapshot_delta "<antes>" "<depois>"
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

# delta_of "<linhas de snapshot_delta>" <etiqueta>
delta_of() {
  printf '%s\n' "$1" | awk -v k="$2" '$1 == k { print $2 }'
}

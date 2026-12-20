#!/usr/bin/env bash
# Redis Sentinel: estado dos Sentinels, configuração injetada nos serviços, ligação das apps
# ao Sentinel (e não a Cluster) e failover real com o serviço a continuar a responder.
#
# Uso:
#   ./test-redis-sentinel.sh                 (instância aircraft)
#   REDIS_INSTANCE=route ./test-redis-sentinel.sh
#   NO_FAILOVER=1 ./test-redis-sentinel.sh   (só as verificações que não alteram o cluster)
#
# Variáveis:
#   NS, REDIS_INSTANCE (omissão: aircraft), API_PATH (omissão: /api/hangar/aircraft),
#   REQUESTS (omissão: 30, um pedido a cada 2 s), NO_FAILOVER
#
# O teste de failover apaga o pod primary do Redis da instância escolhida.
set -u
source "$(dirname "$0")/lib.sh"
trap stop_forwards EXIT
require_cluster

INST="${REDIS_INSTANCE:-aircraft}"
SVC="${INST}-service"
MASTER="${INST}-primary"
SENTINEL_POD="redis-ha-${INST}-sentinel-0"
API_PATH="${API_PATH:-/api/hangar/aircraft}"
REQUESTS="${REQUESTS:-30}"
REPLICAS_EXPECTED=2
SENTINELS_OTHERS_EXPECTED=2

# sx <comando sentinel...>
sx() { kubectl -n "$NS" exec "$SENTINEL_POD" -- redis-cli -p 26379 "$@" 2>/dev/null; }

# rx <pod> <comando redis...>
rx() { local pod="$1"; shift; kubectl -n "$NS" exec "$pod" -- redis-cli "$@" 2>/dev/null; }

# Nome do pod do primary atual. O Sentinel pode devolver o hostname (redis-ha-X-0.headless...)
# ou, depois de um failover, o IP de uma réplica; nos dois casos converte-se para o nome do pod.
master_pod() {
  local host
  host=$(sx --raw sentinel get-master-addr-by-name "$MASTER" | sed -n '1p')
  [ -n "$host" ] || return 1
  case "$host" in
    redis-ha-*) echo "${host%%.*}" ;;
    *)
      kubectl -n "$NS" get pods -l "app=redis-ha-$INST" \
        -o jsonpath='{range .items[*]}{.metadata.name} {.status.podIP}{"\n"}{end}' |
        awk -v ip="$host" '$2 == ip { print $1; exit }'
      ;;
  esac
}

# Conta as entradas cujo valor de "flags" é exatamente $1 (stdin: output --raw do Sentinel).
# "slave" / "sentinel" = saudável; "s_down,slave", "o_down,sentinel", etc. não contam.
# (Não se usa grep em "slave": o valor também aparece em "role-reported" e contaria o dobro.)
count_flags() {
  awk -v want="$1" '
    { sub(/\r$/, "") }
    $0 == "flags" { getline; sub(/\r$/, ""); if ($0 == want) n++ }
    END { print n + 0 }'
}

healthy_replicas()  { sx --raw sentinel replicas "$MASTER"  | count_flags slave; }
healthy_sentinels() { sx --raw sentinel sentinels "$MASTER" | count_flags sentinel; }

# Espera até $1 (comando) devolver o valor $2, no máximo 20 x 3 s; imprime o último valor.
wait_for_value() {
  local cmd="$1" want="$2" val=""
  for _ in $(seq 1 20); do
    val=$($cmd)
    [ "$val" = "$want" ] && break
    sleep 3
  done
  echo "$val"
}

echo "Teste Redis Sentinel: instância '$INST' (master '$MASTER', serviço '$SVC')"

# ---------------------------------------------------------------------------------------
echo
echo "1) Estado dos Sentinels e do Redis"

ready=$(kubectl -n "$NS" get sts "redis-ha-$INST-sentinel" -o jsonpath='{.status.readyReplicas}' 2>/dev/null)
check "Sentinels prontos" 3 "${ready:-0}"
ready=$(kubectl -n "$NS" get sts "redis-ha-$INST" -o jsonpath='{.status.readyReplicas}' 2>/dev/null)
check "pods Redis prontos" 3 "${ready:-0}"

MPOD=$(master_pod)
if [ -z "$MPOD" ]; then
  fail "o Sentinel devolve o primary de $MASTER"
  summary
  exit 1
fi
ok "primary atual: $MPOD"

check "role do primary" master "$(rx "$MPOD" role | head -1)"

quorum=$(sx sentinel ckquorum "$MASTER")
case "$quorum" in OK*) ok "quorum alcançável ($quorum)" ;; *) fail "quorum alcançável ($quorum)" ;; esac

check "réplicas saudáveis no Sentinel (flags=slave)" "$REPLICAS_EXPECTED" "$(healthy_replicas)"
check "outros Sentinels saudáveis (flags=sentinel)" "$SENTINELS_OTHERS_EXPECTED" "$(healthy_sentinels)"
check "réplicas ligadas ao primary" "$REPLICAS_EXPECTED" \
  "$(rx "$MPOD" info replication | tr -d '\r' | awk -F: '$1 == "connected_slaves" { print $2 }')"

# ---------------------------------------------------------------------------------------
echo
echo "2) Configuração injetada no $SVC (Sentinel, sem Cluster)"

CM="$SVC-config"
cfg_master=$(kubectl -n "$NS" get cm "$CM" -o jsonpath='{.data.SPRING_DATA_REDIS_SENTINEL_MASTER}' 2>/dev/null)
cfg_nodes=$(kubectl -n "$NS" get cm "$CM" -o jsonpath='{.data.SPRING_DATA_REDIS_SENTINEL_NODES}' 2>/dev/null)
check "SPRING_DATA_REDIS_SENTINEL_MASTER" "$MASTER" "$cfg_master"
echo "   SENTINEL_NODES = $cfg_nodes"
n_nodes=$(printf '%s' "$cfg_nodes" | tr ',' '\n' | grep -c '[^[:space:]]' || true)
check_min "endereços Sentinel configurados" 3 "$n_nodes"

if kubectl -n "$NS" get cm "$CM" application-config -o yaml 2>/dev/null |
   grep -qE 'SPRING_(DATA_)?REDIS_CLUSTER_NODES'; then
  fail "não há SPRING_*REDIS_CLUSTER_NODES nos ConfigMaps"
else
  ok "não há SPRING_*REDIS_CLUSTER_NODES nos ConfigMaps"
fi

# ---------------------------------------------------------------------------------------
echo
echo "3) Os pods do $SVC estão ligados ao primary Redis"

start_forwards keycloak:8180 api-gateway:7979
TOKEN=$(get_token planner "$AISAFE_PLANNER_PASSWORD")
if [ -z "$TOKEN" ]; then
  fail "token do planner"
  summary
  exit 1
fi

api_code() { http_code -H "Authorization: Bearer $TOKEN" "https://localhost:7979$API_PATH"; }

# O Lettuce liga de forma preguiçosa: faz-se tráfego antes de olhar para as ligações.
for _ in 1 2 3 4 5 6; do api_code >/dev/null; done
check "pedido ao gateway antes do failover" 200 "$(api_code)"

clients=$(rx "$MPOD" client list)
for entry in $(kubectl -n "$NS" get pods -l "app=$SVC" \
    -o jsonpath='{range .items[*]}{.metadata.name}={.status.podIP}{"\n"}{end}'); do
  pod="${entry%%=*}"; ip="${entry##*=}"
  n=$(printf '%s\n' "$clients" | grep -c "addr=$ip:" || true)
  check_min "$pod com ligação ao primary $MPOD" 1 "$n"
done

if [ -n "${NO_FAILOVER:-}" ]; then
  echo
  echo "NO_FAILOVER definido: a saltar o failover."
  summary
  exit $?
fi

# ---------------------------------------------------------------------------------------
echo
echo "4) Failover: apagar o primary $MPOD"

KEY="sentinel-test:$(date +%s)"
rx "$MPOD" set "$KEY" ok >/dev/null
sleep 1   # a replicação é assíncrona
check "chave escrita no primary" ok "$(rx "$MPOD" get "$KEY" | tr -d '\r')"

OLD="$MPOD"
NEW=""
T0=$(date +%s)
kubectl -n "$NS" delete pod "$OLD" --wait=false >/dev/null
echo "   a chamar $API_PATH ($REQUESTS pedidos, um a cada 2 s)"

CODES=()
for i in $(seq 1 "$REQUESTS"); do
  CODES+=("$(api_code)")
  if [ -z "$NEW" ]; then
    cur=$(master_pod || true)
    if [ -n "$cur" ] && [ "$cur" != "$OLD" ]; then
      NEW="$cur"
      echo "   novo primary: $NEW (após $(( $(date +%s) - T0 )) s)"
    fi
  fi
  sleep 2
done
echo "   códigos: ${CODES[*]}"

TOTAL_OK=$(printf '%s\n' "${CODES[@]}" | grep -c '^200$' || true)
LAST_OK=$(printf '%s\n' "${CODES[@]: -10}" | grep -c '^200$' || true)

if [ -n "$NEW" ]; then ok "o Sentinel promoveu uma réplica ($OLD -> $NEW)"; else fail "o Sentinel promoveu uma réplica"; fi
check_min "pedidos com 200 durante o failover (pelo menos metade)" $(( REQUESTS / 2 )) "$TOTAL_OK"
check "últimos 10 pedidos todos com 200" 10 "$LAST_OK"

if [ -n "$NEW" ]; then
  check "role do novo primary" master "$(rx "$NEW" role | head -1)"
  check "chave escrita antes do failover existe no novo primary" ok "$(rx "$NEW" get "$KEY" | tr -d '\r')"
  rx "$NEW" del "$KEY" >/dev/null
fi

# ---------------------------------------------------------------------------------------
echo
echo "5) Recuperação do pod antigo ($OLD)"

if kubectl -n "$NS" wait --for=condition=Ready "pod/$OLD" --timeout=180s >/dev/null 2>&1; then
  ok "$OLD voltou a ficar Ready"
else
  fail "$OLD voltou a ficar Ready"
fi

# O pod antigo deve arrancar como réplica do primary atual (o script consulta o Sentinel).
role=""
for _ in $(seq 1 20); do
  role=$(rx "$OLD" role | head -1)
  [ "$role" = "slave" ] && break
  sleep 3
done
check "$OLD regressou como réplica" slave "$role"

# O Sentinel pode demorar uns segundos a limpar o s_down do pod antigo: espera-se pela convergência.
check "réplicas saudáveis no Sentinel (flags=slave)" "$REPLICAS_EXPECTED" \
  "$(wait_for_value healthy_replicas "$REPLICAS_EXPECTED")"
check "outros Sentinels saudáveis (flags=sentinel)" "$SENTINELS_OTHERS_EXPECTED" \
  "$(wait_for_value healthy_sentinels "$SENTINELS_OTHERS_EXPECTED")"
quorum=$(sx sentinel ckquorum "$MASTER")
case "$quorum" in OK*) ok "quorum alcançável ($quorum)" ;; *) fail "quorum alcançável ($quorum)" ;; esac

summary
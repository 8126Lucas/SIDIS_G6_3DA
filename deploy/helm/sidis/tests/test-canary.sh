#!/usr/bin/env bash
# Canary do flight-service (rácio de réplicas: stable + canary atrás do mesmo Service).
#
#   ./test-canary.sh                  teste completo (caminho feliz + falha com rollback)
#   ./test-canary.sh auto <tag>       canary gradual com validação e rollback automático
#   ./test-canary.sh start <tag> | step <n> | promote | rollback | status
#
# Variáveis: NS, RELEASE, CANARY_TOTAL (pods do flight-service), CANARY_STEPS,
#            SOAK, HELM_TIMEOUT, VALUES_FILE, STABLE_TAG, NEW_TAG, SMOKE_PATHS
source "$(dirname "$0")/lib.sh"

CHART="$(cd "$TESTS_DIR/.." && pwd)"
RELEASE="${RELEASE:-sidis}"
SVC=flight-service
PORT=8111
TOTAL="${CANARY_TOTAL:-3}"
STEPS=(${CANARY_STEPS:-1 2})               # réplicas canary por etapa (1/4=25%, 2/4=50%)
SOAK="${SOAK:-60}"                         # observação por etapa (propagação no Eureka)
HELM_TIMEOUT="${HELM_TIMEOUT:-5m}"
STABLE_TAG="${STABLE_TAG:-v1}"
NEW_TAG="${NEW_TAG:-v2}"
SMOKE_PATHS="${SMOKE_PATHS:-/actuator/health/liveness}"   # acrescenta endpoints do flight-service
VALUES_FILE="${VALUES_FILE-$CHART/values-local.yaml}"

log() { echo "[$(date +%T)] $*"; }

img_tag() {
  kubectl -n "$NS" get deploy "$1" -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null | sed 's/.*://'
}

# helm_apply <tag estável> <canary on|off> <tag canary> <réplicas canary>
helm_apply() {
  local extra=()
  [ -n "$VALUES_FILE" ] && [ -f "$VALUES_FILE" ] && extra=(-f "$VALUES_FILE")
  helm upgrade --install "$RELEASE" "$CHART" -n "$NS" ${extra[@]+"${extra[@]}"} \
    --set "services.$SVC.tag=$1" \
    --set "services.$SVC.replicas=$(( TOTAL - $4 ))" \
    --set "canary.$SVC.enabled=$2" \
    --set "canary.$SVC.tag=$3" \
    --set "canary.$SVC.replicas=$4" \
    --wait --timeout "$HELM_TIMEOUT"
}

# Valida o canary: sem restarts, readiness UP, smoke, instâncias registadas no Eureka
validate() {
  local before=$FAIL_COUNT pods pod restarts pf code p n i
  pods=$(kubectl -n "$NS" get pod -l "app=$SVC,track=canary" -o jsonpath='{.items[*].metadata.name}')
  if [ -z "$pods" ]; then fail "existem pods canary"; return 1; fi
  pod=${pods%% *}

  restarts=$(kubectl -n "$NS" get pod -l "app=$SVC,track=canary" \
    -o jsonpath='{range .items[*]}{.status.containerStatuses[0].restartCount}{"\n"}{end}' | awk '{s+=$1} END{print s+0}')
  check "restarts no canary" 0 "$restarts"

  kubectl -n "$NS" port-forward "pod/$pod" 18111:$PORT >/dev/null 2>&1 & pf=$!
  sleep 3
  code=$(http_code "http://localhost:18111/actuator/health/readiness")
  check "canary readiness" 200 "$code"
  for p in $SMOKE_PATHS; do
    code=$(http_code "http://localhost:18111$p")
    case "$code" in                          # 2xx ou 401/403 = vivo (e protegido); 5xx/000 = falha
      2*|401|403) ok "smoke $p ($code)" ;;
      *)          fail "smoke $p ($code)" ;;
    esac
  done
  kill "$pf" 2>/dev/null

  start_forwards discovery-node1:8761
  for i in 1 2 3 4 5 6; do                   # até ~30 s para o Eureka refletir
    n=$(curl -s --max-time 5 http://localhost:8761/eureka/apps/FLIGHT-SERVICE | grep -c '<instanceId>')
    [ "$n" -eq "$TOTAL" ] && break
    sleep 5
  done
  check "instâncias FLIGHT-SERVICE no Eureka" "$TOTAL" "$n"
  stop_forwards

  [ "$FAIL_COUNT" -eq "$before" ]
}

cmd_status() { kubectl -n "$NS" get deploy,pod -l "app=$SVC" -L track -o wide; }

cmd_start() {
  local stable; stable=$(img_tag "$SVC")
  [ -n "$stable" ] || { log "$SVC não existe em $NS"; exit 2; }
  log "stable=$stable canary=$1 réplicas=${STEPS[0]}/$TOTAL"
  helm_apply "$stable" true "$1" "${STEPS[0]}"
}

cmd_step() {
  local stable canary
  stable=$(img_tag "$SVC"); canary=$(img_tag "$SVC-canary")
  [ -n "$canary" ] || { log "canary não existe"; exit 2; }
  log "canary a $1/$TOTAL ($(( $1 * 100 / TOTAL ))%)"
  helm_apply "$stable" true "$canary" "$1"
}

cmd_promote() {
  local new; new=$(img_tag "$SVC-canary")
  [ -n "$new" ] || { log "sem canary para promover"; exit 2; }
  log "PROMOÇÃO: stable passa a $new (rolling update) e canary é removido"
  helm_apply "$new" false "" 0
}

cmd_rollback() {
  local stable; stable=$(img_tag "$SVC")
  log "ROLLBACK: canary removido; a versão estável ($stable) nunca foi tocada"
  kubectl -n "$NS" scale deploy "$SVC-canary" --replicas=0 >/dev/null 2>&1   # efeito imediato
  helm_apply "$stable" false "" 0
  kubectl -n "$NS" delete deploy "$SVC-canary" --ignore-not-found
}

# Canary completo; devolve 0 se promoveu, 1 se fez rollback
run_canary() {
  local tag=$1 n stable
  stable=$(img_tag "$SVC")
  for n in "${STEPS[@]}"; do
    log "=== etapa: $n/$TOTAL réplicas canary ($(( n * 100 / TOTAL ))%) ==="
    if ! helm_apply "$stable" true "$tag" "$n"; then
      log "deploy do canary falhou"; cmd_rollback; return 1
    fi
    log "a observar ${SOAK}s"; sleep "$SOAK"
    if ! validate; then
      log "validação do canary falhou"; cmd_rollback; return 1
    fi
  done
  cmd_promote
}

cmd_test() {
  local before after
    local cur; cur=$(img_tag "$SVC")
    STABLE_TAG="${STABLE_TAG:-$cur}"
    NEW_TAG="${NEW_TAG:-$([ "$STABLE_TAG" = v2 ] && echo v1 || echo v2)}"
  exec > >(tee "$TESTS_DIR/canary-results-$(date +%Y%m%d-%H%M%S).txt") 2>&1
  echo "== Canary do $SVC: TOTAL=$TOTAL, etapas=${STEPS[*]} =="

  echo; echo "== Estado inicial =="
  check "tag estável inicial" "$STABLE_TAG" "$(img_tag "$SVC")"
  check "canary inexistente" "" "$(img_tag "$SVC-canary")"

  echo; echo "== 1. Caminho feliz: $STABLE_TAG -> $NEW_TAG =="
  if run_canary "$NEW_TAG"; then ok "canary promovido"; else fail "canary promovido"; fi
  check "tag estável após promoção" "$NEW_TAG" "$(img_tag "$SVC")"
  check "canary removido" "" "$(img_tag "$SVC-canary")"
  check "pods disponíveis" "$TOTAL" "$(kubectl -n "$NS" get deploy "$SVC" -o jsonpath='{.status.availableReplicas}')"

  echo; echo "== 2. Falha: tag inexistente -> rollback automático =="
  before=$(img_tag "$SVC")
  HELM_TIMEOUT=90s SOAK=5 run_canary "tag-inexistente" && fail "o canary mau não devia ser promovido" || ok "canary mau recusado"
  after=$(img_tag "$SVC")
  check "tag estável intacta" "$before" "$after"
  check "canary removido" "" "$(img_tag "$SVC-canary")"
  check "pods estáveis disponíveis" "$TOTAL" "$(kubectl -n "$NS" get deploy "$SVC" -o jsonpath='{.status.availableReplicas}')"

  stop_forwards
  summary
}

require_cluster
trap stop_forwards EXIT
case "${1:-test}" in
  test)     cmd_test ;;
  auto)     run_canary "${2:?tag}" ;;
  start)    cmd_start "${2:?tag}" ;;
  step)     cmd_step "${2:?n}" ;;
  promote)  cmd_promote ;;
  rollback) cmd_rollback ;;
  status)   cmd_status ;;
  *) echo "uso: $0 [test|auto <tag>|start <tag>|step <n>|promote|rollback|status]"; exit 1 ;;
esac
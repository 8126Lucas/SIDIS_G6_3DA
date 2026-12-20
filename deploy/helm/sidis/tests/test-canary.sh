#!/usr/bin/env bash
# Canary do flight-service (stable + canary atrás do mesmo Service).
#
#   ./test-canary.sh                         teste completo
#   ./test-canary.sh auto <tag>              canary gradual com rollback automático
#   ./test-canary.sh start <tag>             inicia canary
#   ./test-canary.sh step <n>                altera o número de réplicas canary
#   ./test-canary.sh promote                 promove o canary
#   ./test-canary.sh rollback                remove canary e mantém stable
#   ./test-canary.sh status                  mostra deployments e pods
#
# Variáveis:
#   NS, RELEASE, CANARY_TOTAL, CANARY_STEPS,
#   SOAK, HELM_TIMEOUT, VALUES_FILE, STABLE_TAG, NEW_TAG

source "$(dirname "$0")/lib.sh"

CHART="$(cd "$TESTS_DIR/.." && pwd)"
RELEASE="${RELEASE:-sidis}"
SVC="flight-service"
TOTAL="${CANARY_TOTAL:-4}"
SOAK="${SOAK:-60}"
HELM_TIMEOUT="${HELM_TIMEOUT:-5m}"
STABLE_TAG="${STABLE_TAG:-}"
NEW_TAG="${NEW_TAG:-}"
VALUES_FILE="${VALUES_FILE:-$CHART/values.yaml}"

read -r -a STEPS <<< "${CANARY_STEPS:-1 2}"

log() {
  echo "[$(date +%T)] $*"
}

# Verificações da configuração.
if ! [[ "$TOTAL" =~ ^[1-9][0-9]*$ ]]; then
  echo "ERRO: CANARY_TOTAL tem de ser um inteiro positivo."
  exit 2
fi

if ! [[ "$SOAK" =~ ^[0-9]+$ ]]; then
  echo "ERRO: SOAK tem de ser um inteiro >= 0."
  exit 2
fi

if [ "${#STEPS[@]}" -eq 0 ]; then
  echo "ERRO: CANARY_STEPS não pode estar vazio."
  exit 2
fi

previous=0
for step in "${STEPS[@]}"; do
  if ! [[ "$step" =~ ^[1-9][0-9]*$ ]] ||
     [ "$step" -ge "$TOTAL" ] ||
     [ "$step" -le "$previous" ]; then
    echo "ERRO: CANARY_STEPS deve conter inteiros crescentes entre 1 e $((TOTAL - 1))."
    exit 2
  fi
  previous="$step"
done

# Devolve apenas a tag da imagem de um Deployment.
img_tag() {
  kubectl -n "$NS" get deployment "$1" \
    -o jsonpath='{.spec.template.spec.containers[0].image}' 2>/dev/null |
    sed 's/.*://'
}

# helm_apply <tag estável> <canary true|false> <tag canary> <réplicas canary>
helm_apply() {
  local stable_tag="$1"
  local canary_enabled="$2"
  local canary_tag="$3"
  local canary_replicas="$4"
  local stable_replicas
  local extra=()

  if ! [[ "$canary_replicas" =~ ^[0-9]+$ ]] ||
     [ "$canary_replicas" -ge "$TOTAL" ]; then
    log "ERRO: número de réplicas canary inválido: $canary_replicas"
    return 1
  fi

  stable_replicas=$((TOTAL - canary_replicas))

  if [ -n "$VALUES_FILE" ] && [ -f "$VALUES_FILE" ]; then
    extra=(-f "$VALUES_FILE")
  fi

  helm upgrade --install "$RELEASE" "$CHART" \
    -n "$NS" \
    "${extra[@]}" \
    --set "services.$SVC.tag=$stable_tag" \
    --set "services.$SVC.replicas=$stable_replicas" \
    --set "canary.$SVC.enabled=$canary_enabled" \
    --set "canary.$SVC.tag=$canary_tag" \
    --set "canary.$SVC.replicas=$canary_replicas" \
    --wait \
    --timeout "$HELM_TIMEOUT"
}

# Valida o estado dos Pods, Deployments e registos Eureka.
# validate <réplicas canary esperadas>
validate() {
  local expected_canary="$1"
  local before="$FAIL_COUNT"
  local pods ready restarts canary_ready stable_ready total_ready
  local n=0 i

  if ! [[ "$expected_canary" =~ ^[1-9][0-9]*$ ]] ||
     [ "$expected_canary" -ge "$TOTAL" ]; then
    log "ERRO: número esperado de réplicas canary inválido."
    return 1
  fi

  log "A validar $expected_canary Pods canary..."

  for i in {1..30}; do
    pods=$(kubectl -n "$NS" get pods \
      -l "app=$SVC,track=canary" \
      -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}' \
      2>/dev/null || true)

    n=$(printf '%s\n' "$pods" | grep -c '[^[:space:]]' || true)
    ready=$(kubectl -n "$NS" get pods \
      -l "app=$SVC,track=canary" \
      -o jsonpath='{range .items[*]}{.status.containerStatuses[0].ready}{"\n"}{end}' \
      2>/dev/null | grep -c '^true$' || true)
    if [ "$n" -eq "$expected_canary" ] &&
       [ "$ready" -eq "$expected_canary" ]; then
      break
    fi
    sleep 5
  done

  check "número de Pods canary" "$expected_canary" "$n"
  check "Pods canary Ready" "$expected_canary" "$ready"
  if [ -z "$pods" ]; then
    fail "existem Pods canary"
    return 1
  fi

  restarts=$(kubectl -n "$NS" get pods \
    -l "app=$SVC,track=canary" \
    -o jsonpath='{range .items[*]}{.status.containerStatuses[0].restartCount}{"\n"}{end}' \
    2>/dev/null | awk '{s += $1} END {print s+0}')
  check "restarts no canary" 0 "$restarts"

  canary_ready=$(kubectl -n "$NS" get deployment "$SVC-canary" \
    -o jsonpath='{.status.readyReplicas}' 2>/dev/null)
  canary_ready="${canary_ready:-0}"

  check "réplicas Ready no Deployment canary" \
    "$expected_canary" "$canary_ready"

  stable_ready=$(kubectl -n "$NS" get deployment "$SVC" \
    -o jsonpath='{.status.readyReplicas}' 2>/dev/null)
  stable_ready="${stable_ready:-0}"

  check "réplicas estáveis Ready" \
    "$((TOTAL - expected_canary))" "$stable_ready"
  total_ready=$((stable_ready + canary_ready))
  check "total de réplicas Ready" "$TOTAL" "$total_ready"

start_forwards discovery-node1:8761
n=0
for i in 1 2 3 4 5 6; do
  n=$(curl -fsS --max-time 5 \
    -H "Accept: application/json" \
    http://localhost:8761/eureka/apps/FLIGHT-SERVICE 2>/dev/null |
    jq -r '
      (.application.instance // []) |
      if type == "array" then length
      elif type == "object" then 1
      else 0
      end
    ' 2>/dev/null || echo 0)

  n="${n:-0}"
  [ "$n" -eq "$TOTAL" ] && break
  sleep 5
done
check "instâncias FLIGHT-SERVICE no Eureka" "$TOTAL" "$n"
stop_forwards
  [ "$FAIL_COUNT" -eq "$before" ]
}

cmd_status() {
  kubectl -n "$NS" get deploy,pod \
    -l "app=$SVC" -L track -o wide
}

cmd_start() {
  local stable
  stable=$(img_tag "$SVC")
  [ -n "$stable" ] || {
    log "$SVC não existe em $NS."
    return 2
  }
  log "stable=$stable canary=$1 réplicas=${STEPS[0]}/$TOTAL"
  helm_apply "$stable" true "$1" "${STEPS[0]}"
}

cmd_step() {
  local stable canary
  local replicas="$1"
  if ! [[ "$replicas" =~ ^[1-9][0-9]*$ ]] ||
     [ "$replicas" -ge "$TOTAL" ]; then
    log "ERRO: step tem de ser um inteiro entre 1 e $((TOTAL - 1))."
    return 2
  fi
  stable=$(img_tag "$SVC")
  canary=$(img_tag "$SVC-canary")
  [ -n "$stable" ] || {
    log "Deployment estável não existe."
    return 2
  }
  [ -n "$canary" ] || {
    log "Canary não existe."
    return 2
  }
  log "canary a $replicas/$TOTAL ($((replicas * 100 / TOTAL))%)"
  helm_apply "$stable" true "$canary" "$replicas"
}

cmd_promote() {
  local new
  new=$(img_tag "$SVC-canary")
  [ -n "$new" ] || {
    log "Sem canary para promover."
    return 2
  }
  log "PROMOÇÃO: stable passa a $new e canary é removido."
  helm_apply "$new" false "" 0
}

cmd_rollback() {
  local stable
  stable=$(img_tag "$SVC")
  [ -n "$stable" ] || {
    log "ERRO: não foi possível identificar a versão estável."
    return 2
  }
  log "ROLLBACK: remover canary; manter stable=$stable."
  kubectl -n "$NS" scale deployment "$SVC-canary" \
    --replicas=0 >/dev/null 2>&1 || true
  helm_apply "$stable" false "" 0 || return 1
  kubectl -n "$NS" delete deployment "$SVC-canary" \
    --ignore-not-found
}

# Canary gradual; devolve 0 se promoveu, 1 se fez rollback.
run_canary() {
  local tag="$1"
  local n stable
  [ -n "$tag" ] || {
    log "ERRO: tens de indicar a tag da imagem canary."
    return 2
  }

  stable=$(img_tag "$SVC")
  [ -n "$stable" ] || {
    log "ERRO: Deployment estável $SVC não existe."
    return 2
  }
  if [ "$stable" = "$tag" ]; then
    log "ERRO: a tag canary ($tag) é igual à tag estável ($stable)."
    return 2
  fi

  log "Versão estável atual: $stable"
  log "Nova versão canary: $tag"
  for n in "${STEPS[@]}"; do
    log "=== etapa: $n/$TOTAL réplicas canary ($((n * 100 / TOTAL))%) ==="
    if ! helm_apply "$stable" true "$tag" "$n"; then
      log "Deploy do canary falhou."
      cmd_rollback
      return 1
    fi
    log "A observar durante ${SOAK}s..."
    sleep "$SOAK"
    if ! validate "$n"; then
      log "Validação do canary falhou."
      cmd_rollback
      return 1
    fi
  done
  cmd_promote
}

cmd_test() {
  local before after cur
  cur=$(img_tag "$SVC")
  [ -n "$cur" ] || {
    log "ERRO: Deployment $SVC não existe."
    return 2
  }

  STABLE_TAG="${STABLE_TAG:-$cur}"
  if [ -z "$NEW_TAG" ]; then
    case "$STABLE_TAG" in
      v1) NEW_TAG="v2" ;;
      v2) NEW_TAG="v1" ;;
      *)
        log "Define NEW_TAG explicitamente para testar a partir de $STABLE_TAG."
        return 2
        ;;
    esac
  fi

  exec > >(tee "$TESTS_DIR/canary-results-$(date +%Y%m%d-%H%M%S).txt") 2>&1
  echo "== Canary do $SVC: TOTAL=$TOTAL, etapas=${STEPS[*]} =="
  echo
  echo "== Estado inicial =="
  check "tag estável inicial" "$STABLE_TAG" "$(img_tag "$SVC")"
  check "canary inexistente" "" "$(img_tag "$SVC-canary")"
  echo
  echo "== 1. Caminho feliz: $STABLE_TAG -> $NEW_TAG =="
  if run_canary "$NEW_TAG"; then
    ok "canary promovido"
  else
    fail "canary promovido"
  fi

  check "tag estável após promoção" "$NEW_TAG" "$(img_tag "$SVC")"
  check "canary removido" "" "$(img_tag "$SVC-canary")"
  check "Pods disponíveis" "$TOTAL" \
    "$(kubectl -n "$NS" get deployment "$SVC" \
      -o jsonpath='{.status.availableReplicas}' 2>/dev/null)"
  echo
  echo "== 2. Falha: tag inexistente -> rollback automático =="

  before=$(img_tag "$SVC")
  if HELM_TIMEOUT=90s SOAK=5 run_canary "tag-inexistente"; then
    fail "o canary inválido não devia ser promovido"
  else
    ok "canary inválido recusado"
  fi

  after=$(img_tag "$SVC")
  check "tag estável intacta" "$before" "$after"
  check "canary removido" "" "$(img_tag "$SVC-canary")"
  check "Pods estáveis disponíveis" "$TOTAL" \
    "$(kubectl -n "$NS" get deployment "$SVC" \
      -o jsonpath='{.status.availableReplicas}' 2>/dev/null)"
  stop_forwards
  summary
}

require_cluster
trap stop_forwards EXIT

case "${1:-test}" in
  test)
    cmd_test
    ;;
  auto)
    run_canary "${2:?Indica a tag da imagem canary}"
    ;;
  start)
    cmd_start "${2:?Indica a tag da imagem canary}"
    ;;
  step)
    cmd_step "${2:?Indica o número de réplicas canary}"
    ;;
  promote)
    cmd_promote
    ;;
  rollback)
    cmd_rollback
    ;;
  status)
    cmd_status
    ;;
  *)
    echo "Uso: $0 [test|auto <tag>|start <tag>|step <n>|promote|rollback|status]"
    exit 1
    ;;
esac

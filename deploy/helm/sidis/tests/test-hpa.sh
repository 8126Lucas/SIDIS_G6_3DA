#!/usr/bin/env bash

# Teste de carga do HPA do maintenance-service.
# Gera carga CPU diretamente nos pods, sem chamar endpoints da aplicação.
# Valida configuração, métricas, scale-up, scale-down e limites de réplicas.
# Guarda toda a execução num ficheiro TXT.
#
# Uso:
#   chmod +x test-hpa.sh
#   ./test-hpa.sh
#
# Variáveis opcionais:
#   NS=sidis
#   DEPLOY=maintenance-service
#   LOAD_SECONDS=240
#   COOLDOWN_SECONDS=360
#   INTERVAL=10

set -uo pipefail

NS="${NS:-sidis}"
DEPLOY="${DEPLOY:-maintenance-service}"
LOAD_SECONDS="${LOAD_SECONDS:-240}"
COOLDOWN_SECONDS="${COOLDOWN_SECONDS:-360}"
INTERVAL="${INTERVAL:-10}"

HPA="$DEPLOY"
SELECTOR="app=$DEPLOY"

TIMESTAMP=$(date '+%Y%m%d-%H%M%S')
LOG="hpa-results-${TIMESTAMP}.txt"

PASS=0
FAIL=0
WARN=0
PEAK_REPLICAS=0
INITIAL_REPLICAS=0
MIN_REPLICAS=0
MAX_REPLICAS=0
CPU_TARGET=0

# Regista tudo no terminal e no ficheiro.
exec > >(tee -a "$LOG") 2>&1

echo "======================================================"
echo " TESTE DE CARGA HPA - $DEPLOY"
echo " Data: $(date)"
echo " Namespace: $NS"
echo " Log: $LOG"
echo "======================================================"
echo

check() {
    local description="$1"
    local expected="$2"
    local actual="$3"

    if [ "$expected" = "$actual" ]; then
        echo "[PASS] $description"
        PASS=$((PASS + 1))
    else
        echo "[FAIL] $description | Esperado: $expected | Obtido: $actual"
        FAIL=$((FAIL + 1))
    fi
}

check_min() {
    local description="$1"
    local minimum="$2"
    local actual="$3"

    if [ "$actual" -ge "$minimum" ] 2>/dev/null; then
        echo "[PASS] $description | $actual >= $minimum"
        PASS=$((PASS + 1))
    else
        echo "[FAIL] $description | $actual < $minimum"
        FAIL=$((FAIL + 1))
    fi
}

warn() {
    echo "[WARN] $1"
    WARN=$((WARN + 1))
}

require_command() {
    command -v "$1" >/dev/null 2>&1 || {
        echo "[ERROR] Comando obrigatório em falta: $1"
        exit 1
    }
}

get_replicas() {
    kubectl get deployment "$DEPLOY" -n "$NS" \
        -o jsonpath='{.spec.replicas}' 2>/dev/null
}

get_running_pods() {
    kubectl get pods -n "$NS" \
        -l "$SELECTOR" \
        --field-selector=status.phase=Running \
        -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}' \
        2>/dev/null
}

# Inicia um processo de CPU em cada pod.
# O processo é guardado com um PID para permitir a sua remoção.
start_load() {
    local pod="$1"

    kubectl exec -n "$NS" "$pod" -- sh -c '
        if [ ! -f /tmp/hpa-load.pid ] ||
           ! kill -0 "$(cat /tmp/hpa-load.pid)" 2>/dev/null; then
            (while :; do :; done) >/dev/null 2>&1 &
            echo $! > /tmp/hpa-load.pid
        fi
    ' >/dev/null 2>&1
}

# Remove apenas os processos de carga criados por este teste.
stop_load() {
    echo
    echo "A remover os processos de carga..."

    local pods
    pods=$(get_running_pods || true)

    while IFS= read -r pod; do
        [ -z "$pod" ] && continue

        kubectl exec -n "$NS" "$pod" -- sh -c '
            if [ -f /tmp/hpa-load.pid ]; then
                kill "$(cat /tmp/hpa-load.pid)" 2>/dev/null || true
                rm -f /tmp/hpa-load.pid
            fi
        ' >/dev/null 2>&1 || true
    done <<< "$pods"
}

cleanup() {
    stop_load
}

trap cleanup EXIT INT TERM

snapshot() {
    local phase="$1"

    echo
    echo "[$(date '+%H:%M:%S')] $phase"

    kubectl get hpa "$HPA" -n "$NS" || true
    kubectl get deployment "$DEPLOY" -n "$NS" || true

    echo
    echo "CPU dos pods:"
    kubectl top pods -n "$NS" -l "$SELECTOR" 2>&1 || true

    local replicas
    replicas=$(get_replicas)
    replicas="${replicas:-0}"

    if [ "$replicas" -gt "$PEAK_REPLICAS" ]; then
        PEAK_REPLICAS="$replicas"
    fi
}

echo "1) Verificação dos pré-requisitos"

require_command kubectl
require_command date
require_command tee

kubectl get namespace "$NS" >/dev/null 2>&1 || {
    echo "[ERROR] Namespace $NS não existe."
    exit 1
}

kubectl get deployment "$DEPLOY" -n "$NS" >/dev/null 2>&1 || {
    echo "[ERROR] Deployment $DEPLOY não existe."
    exit 1
}

kubectl get hpa "$HPA" -n "$NS" >/dev/null 2>&1 || {
    echo "[ERROR] HPA $HPA não existe."
    exit 1
}

echo "[PASS] Cluster, Deployment e HPA encontrados."
PASS=$((PASS + 1))


echo
echo "2) Validação da configuração do HPA"

MIN_REPLICAS=$(kubectl get hpa "$HPA" -n "$NS" \
    -o jsonpath='{.spec.minReplicas}')

MAX_REPLICAS=$(kubectl get hpa "$HPA" -n "$NS" \
    -o jsonpath='{.spec.maxReplicas}')

CPU_TARGET=$(kubectl get hpa "$HPA" -n "$NS" \
    -o jsonpath='{.spec.metrics[?(@.resource.name=="cpu")].resource.target.averageUtilization}')

INITIAL_REPLICAS=$(get_replicas)
INITIAL_REPLICAS="${INITIAL_REPLICAS:-0}"
PEAK_REPLICAS="$INITIAL_REPLICAS"

check "Mínimo de réplicas configurado" "2" "$MIN_REPLICAS"
check "Máximo de réplicas configurado" "5" "$MAX_REPLICAS"
check "Target de CPU configurado" "60" "$CPU_TARGET"

SCALE_UP_WINDOW=$(kubectl get hpa "$HPA" -n "$NS" \
    -o jsonpath='{.spec.behavior.scaleUp.stabilizationWindowSeconds}')

SCALE_UP_POLICY=$(kubectl get hpa "$HPA" -n "$NS" \
    -o jsonpath='{.spec.behavior.scaleUp.selectPolicy}')

SCALE_DOWN_WINDOW=$(kubectl get hpa "$HPA" -n "$NS" \
    -o jsonpath='{.spec.behavior.scaleDown.stabilizationWindowSeconds}')

SCALE_DOWN_POLICY=$(kubectl get hpa "$HPA" -n "$NS" \
    -o jsonpath='{.spec.behavior.scaleDown.selectPolicy}')

check "Scale-up stabilizationWindowSeconds" "0" "$SCALE_UP_WINDOW"
check "Scale-up selectPolicy" "Max" "$SCALE_UP_POLICY"
check "Scale-down stabilizationWindowSeconds" "120" "$SCALE_DOWN_WINDOW"
check "Scale-down selectPolicy" "Max" "$SCALE_DOWN_POLICY"

echo
echo "Configuração completa:"
kubectl get hpa "$HPA" -n "$NS" -o yaml

echo
echo "3) Validação dos CPU requests"

CPU_REQUESTS=$(kubectl get deployment "$DEPLOY" -n "$NS" \
    -o jsonpath='{range .spec.template.spec.containers[*]}{.name}{"="}{.resources.requests.cpu}{"\n"}{end}')

echo "$CPU_REQUESTS"

if [ -n "$CPU_REQUESTS" ] && ! echo "$CPU_REQUESTS" | grep -Eq '=$'; then
    echo "[PASS] Os containers têm CPU requests configurados."
    PASS=$((PASS + 1))
else
    echo "[FAIL] Existe pelo menos um container sem CPU request."
    FAIL=$((FAIL + 1))
fi

echo
echo "4) Verificação inicial das métricas"

kubectl top nodes || true
kubectl top pods -n "$NS" -l "$SELECTOR" || true

HPA_METRIC=$(kubectl get hpa "$HPA" -n "$NS" \
    -o jsonpath='{.status.currentMetrics[?(@.resource.name=="cpu")].resource.current.averageUtilization}')

if [ -n "$HPA_METRIC" ]; then
    echo "[PASS] Métrica CPU disponível: ${HPA_METRIC}%"
    PASS=$((PASS + 1))
else
    warn "Métrica CPU ainda indisponível. O teste continuará, mas o HPA poderá não escalar."
fi

echo
echo "Réplicas iniciais: $INITIAL_REPLICAS"

echo
echo "5) TESTE DE SCALE-UP"
echo "Carga CPU durante $LOAD_SECONDS segundos."
echo "O processo será executado em todos os pods em execução."
echo

START=$(date +%s)
LAST_REPORT=0

while true; do
    NOW=$(date +%s)
    ELAPSED=$((NOW - START))

    [ "$ELAPSED" -ge "$LOAD_SECONDS" ] && break

    PODS=$(get_running_pods || true)

    if [ -z "$PODS" ]; then
        warn "Não existem pods Running para receber carga."
    else
        while IFS= read -r pod; do
            [ -z "$pod" ] && continue
            start_load "$pod" || true
        done <<< "$PODS"
    fi

    if [ $((ELAPSED - LAST_REPORT)) -ge 20 ]; then
        snapshot "SCALE-UP - segundo $ELAPSED"
        LAST_REPORT="$ELAPSED"
    fi

    sleep "$INTERVAL"
done

snapshot "FIM DA FASE DE SCALE-UP"

FINAL_LOAD_REPLICAS=$(get_replicas)
FINAL_LOAD_REPLICAS="${FINAL_LOAD_REPLICAS:-0}"

echo
echo "Réplicas iniciais: $INITIAL_REPLICAS"
echo "Pico de réplicas observado: $PEAK_REPLICAS"
echo "Réplicas no final da carga: $FINAL_LOAD_REPLICAS"

if [ "$PEAK_REPLICAS" -gt "$INITIAL_REPLICAS" ]; then
    echo "[PASS] O HPA aumentou o número de réplicas."
    PASS=$((PASS + 1))
else
    echo "[FAIL] O HPA não aumentou o número de réplicas."
    FAIL=$((FAIL + 1))
fi

if [ "$PEAK_REPLICAS" -le "$MAX_REPLICAS" ]; then
    echo "[PASS] O HPA respeitou o máximo de $MAX_REPLICAS réplicas."
    PASS=$((PASS + 1))
else
    echo "[FAIL] O HPA ultrapassou o máximo de réplicas."
    FAIL=$((FAIL + 1))
fi

echo
echo "6) TESTE DE SCALE-DOWN"

stop_load

echo "Carga removida."
echo "A aguardar até $COOLDOWN_SECONDS segundos para o HPA reduzir as réplicas."

START=$(date +%s)
LAST_REPORT=0

while true; do
    NOW=$(date +%s)
    ELAPSED=$((NOW - START))

    [ "$ELAPSED" -ge "$COOLDOWN_SECONDS" ] && break

    if [ $((ELAPSED - LAST_REPORT)) -ge 20 ]; then
        snapshot "SCALE-DOWN - segundo $ELAPSED"
        LAST_REPORT="$ELAPSED"
    fi

    sleep "$INTERVAL"
done

snapshot "FIM DA FASE DE SCALE-DOWN"

FINAL_REPLICAS=$(get_replicas)
FINAL_REPLICAS="${FINAL_REPLICAS:-0}"

echo
echo "Réplicas finais: $FINAL_REPLICAS"
echo "Mínimo configurado: $MIN_REPLICAS"

if [ "$FINAL_REPLICAS" -eq "$MIN_REPLICAS" ]; then
    echo "[PASS] O HPA regressou ao mínimo de réplicas."
    PASS=$((PASS + 1))
elif [ "$FINAL_REPLICAS" -gt "$MIN_REPLICAS" ]; then
    warn "O HPA ainda não regressou ao mínimo. Pode necessitar de mais tempo."
else
    echo "[FAIL] O número de réplicas ficou abaixo do mínimo."
    FAIL=$((FAIL + 1))
fi

if [ "$FINAL_REPLICAS" -ge "$MIN_REPLICAS" ]; then
    echo "[PASS] O HPA respeitou o mínimo de réplicas."
    PASS=$((PASS + 1))
else
    echo "[FAIL] O HPA ficou abaixo do mínimo configurado."
    FAIL=$((FAIL + 1))
fi

echo
echo "7) Eventos do Deployment e HPA"

kubectl describe hpa "$HPA" -n "$NS" || true

echo
kubectl get events -n "$NS" \
    --sort-by='.lastTimestamp' | grep -E "$DEPLOY|SuccessfulRescale|FailedGetResourceMetric|FailedComputeMetrics" || true

echo
echo "======================================================"
echo " RESULTADO FINAL"
echo "======================================================"
echo "Deployment:          $DEPLOY"
echo "Namespace:           $NS"
echo "Réplicas iniciais:   $INITIAL_REPLICAS"
echo "Pico de réplicas:    $PEAK_REPLICAS"
echo "Réplicas finais:     $FINAL_REPLICAS"
echo "Mínimo configurado:  $MIN_REPLICAS"
echo "Máximo configurado:  $MAX_REPLICAS"
echo "Target CPU:          ${CPU_TARGET}%"
echo
echo "PASS: $PASS"
echo "FAIL: $FAIL"
echo "WARN: $WARN"
echo

if [ "$FAIL" -eq 0 ]; then
    echo "[PASS] TESTE CONCLUÍDO SEM FALHAS."
else
    echo "[FAIL] TESTE CONCLUÍDO COM FALHAS."
fi

LOG="$(cd "$(dirname "$0")" && pwd)/hpa-results-${TIMESTAMP}.txt"

echo
echo "Ficheiro de resultados: $LOG"
echo "Fim: $(date)"
echo "======================================================"

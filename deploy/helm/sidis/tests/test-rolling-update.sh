
#!/usr/bin/env bash

# Testa o Rolling Update do maintenance-service com HPA ativo.
#
# Valida:
#   - Estado inicial do Deployment e HPA
#   - Criação de novos pods
#   - Disponibilidade durante o Rolling Update
#   - Respeito por maxSurge e maxUnavailable
#   - Startup, readiness e liveness
#   - Conclusão do Rolling Update
#   - Limites mínimo e máximo do HPA
#
# Não gera carga artificial nem chama endpoints da aplicação.
#
# Pré-requisitos:
#   - kubectl configurado para o cluster SIDIS
#   - Namespace sidis
#   - Deployment maintenance-service
#   - HPA maintenance-service
#
# Uso:
#   chmod +x test-rolling-update.sh
#   ./test-rolling-update.sh
#
# Variáveis opcionais:
#   NS=sidis
#   DEPLOY=maintenance-service
#   TIMEOUT=600
#   INTERVAL=2

set -uo pipefail

NS="${NS:-sidis}"
DEPLOY="${DEPLOY:-maintenance-service}"
HPA="$DEPLOY"

TIMEOUT="${TIMEOUT:-600}"
INTERVAL="${INTERVAL:-2}"

TIMESTAMP=$(date '+%Y%m%d-%H%M%S')
LOG="rolling-update-results-${TIMESTAMP}.txt"

PASS=0
FAIL=0
WARN=0

INITIAL_REPLICAS=0
FINAL_REPLICAS=0
MIN_REPLICAS=0
MAX_REPLICAS=0

MIN_AVAILABLE=999
MAX_TOTAL=0
INITIAL_PODS=""
FINAL_PODS=""

ROLLOUT_STARTED=0

# Terminal + ficheiro TXT.
exec > >(tee -a "$LOG") 2>&1

echo "======================================================"
echo " TESTE ROLLING UPDATE - $DEPLOY"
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

get_field() {
    kubectl get deployment "$DEPLOY" -n "$NS" \
        -o "jsonpath=$1" 2>/dev/null
}

get_replicas() {
    get_field '{.spec.replicas}'
}

get_pod_names() {
    kubectl get pods -n "$NS" \
        -l "app=$DEPLOY" \
        -o jsonpath='{range .items[*]}{.metadata.name}{"\n"}{end}' \
        2>/dev/null
}

get_ready_pods() {
    kubectl get pods -n "$NS" \
        -l "app=$DEPLOY" \
        -o jsonpath='{range .items[?(@.status.phase=="Running")]}{.metadata.name}{" "}{range .status.conditions[?(@.type=="Ready")]}{.status}{end}{"\n"}{end}' \
        2>/dev/null
}

# Converte valores absolutos ou percentagens em números.
# Percentagens de maxUnavailable arredondam para baixo.
# Percentagens de maxSurge arredondam para cima.
resolve_percentage() {
    local raw="$1"
    local replicas="$2"
    local mode="$3"

    if [ -z "$raw" ]; then
        echo 0
        return
    fi

    if [[ "$raw" == *% ]]; then
        local percentage="${raw%\%}"
        local result=$((replicas * percentage))

        if [ "$mode" = "up" ]; then
            result=$(((result + 99) / 100))
        else
            result=$((result / 100))
        fi

        echo "$result"
    else
        echo "$raw"
    fi
}

snapshot() {
    local phase="$1"

    local desired updated ready available total generation observed
    local hpa_replicas

    desired=$(get_field '{.spec.replicas}')
    updated=$(get_field '{.status.updatedReplicas}')
    ready=$(get_field '{.status.readyReplicas}')
    available=$(get_field '{.status.availableReplicas}')
    total=$(get_field '{.status.replicas}')
    generation=$(get_field '{.metadata.generation}')
    observed=$(get_field '{.status.observedGeneration}')

    desired="${desired:-0}"
    updated="${updated:-0}"
    ready="${ready:-0}"
    available="${available:-0}"
    total="${total:-0}"
    generation="${generation:-0}"
    observed="${observed:-0}"

    hpa_replicas=$(kubectl get hpa "$HPA" -n "$NS" \
        -o jsonpath='{.status.currentReplicas}' 2>/dev/null)
    hpa_replicas="${hpa_replicas:-0}"

    echo
    echo "[$(date '+%H:%M:%S')] $phase"

    echo "Deployment:"
    echo "  Desired:   $desired"
    echo "  Updated:   $updated"
    echo "  Ready:     $ready"
    echo "  Available: $available"
    echo "  Total:     $total"

    echo "HPA:"
    echo "  Current replicas: $hpa_replicas"

    echo "Generation:"
    echo "  Current:  $generation"
    echo "  Observed: $observed"

    echo
    echo "Pods:"
    kubectl get pods -n "$NS" -l "app=$DEPLOY" -o wide

    echo
    echo "HPA status:"
    kubectl get hpa "$HPA" -n "$NS"

    if [ "$available" -lt "$MIN_AVAILABLE" ]; then
        MIN_AVAILABLE="$available"
    fi

    if [ "$total" -gt "$MAX_TOTAL" ]; then
        MAX_TOTAL="$total"
    fi

    # Validar maxUnavailable e maxSurge durante o rollout.
    local unavailable_raw surge_raw
    local unavailable_limit surge_limit
    local required_available allowed_total

    unavailable_raw=$(get_field '{.spec.strategy.rollingUpdate.maxUnavailable}')
    surge_raw=$(get_field '{.spec.strategy.rollingUpdate.maxSurge}')

    unavailable_limit=$(resolve_percentage \
        "${unavailable_raw:-25%}" "$desired" down)

    surge_limit=$(resolve_percentage \
        "${surge_raw:-25%}" "$desired" up)

    required_available=$((desired - unavailable_limit))
    allowed_total=$((desired + surge_limit))

    if [ "$available" -ge "$required_available" ]; then
        echo "[PASS] Disponibilidade: $available >= $required_available"
    else
        echo "[FAIL] Disponibilidade abaixo do limite: $available < $required_available"
        FAIL=$((FAIL + 1))
    fi

    if [ "$total" -le "$allowed_total" ]; then
        echo "[PASS] maxSurge respeitado: $total <= $allowed_total"
    else
        echo "[FAIL] maxSurge ultrapassado: $total > $allowed_total"
        FAIL=$((FAIL + 1))
    fi

    if [ "$observed" -ge "$generation" ]; then
        echo "[PASS] Deployment controller observou a geração atual."
    else
        echo "[INFO] A aguardar o Deployment controller."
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

echo "[PASS] Namespace, Deployment e HPA encontrados."
PASS=$((PASS + 1))

echo
echo "2) Verificação do estado inicial"

INITIAL_REPLICAS=$(get_replicas)
INITIAL_REPLICAS="${INITIAL_REPLICAS:-0}"

MIN_REPLICAS=$(kubectl get hpa "$HPA" -n "$NS" \
    -o jsonpath='{.spec.minReplicas}')

MAX_REPLICAS=$(kubectl get hpa "$HPA" -n "$NS" \
    -o jsonpath='{.spec.maxReplicas}')

MIN_REPLICAS="${MIN_REPLICAS:-1}"
MAX_REPLICAS="${MAX_REPLICAS:-1}"

echo "Réplicas iniciais: $INITIAL_REPLICAS"
echo "Mínimo HPA: $MIN_REPLICAS"
echo "Máximo HPA: $MAX_REPLICAS"

check_min "Deployment tem pelo menos o mínimo de réplicas" \
    "$MIN_REPLICAS" "$INITIAL_REPLICAS"

if [ "$INITIAL_REPLICAS" -le "$MAX_REPLICAS" ]; then
    echo "[PASS] Réplicas iniciais dentro do máximo do HPA."
    PASS=$((PASS + 1))
else
    echo "[FAIL] Réplicas iniciais acima do máximo do HPA."
    FAIL=$((FAIL + 1))
fi

INITIAL_PODS=$(get_pod_names)

echo
echo "Pods iniciais:"
echo "$INITIAL_PODS"

kubectl get deployment "$DEPLOY" -n "$NS"
kubectl get hpa "$HPA" -n "$NS"

# Não iniciar se já existir um rollout incompleto.
UPDATED=$(get_field '{.status.updatedReplicas}')
AVAILABLE=$(get_field '{.status.availableReplicas}')

UPDATED="${UPDATED:-0}"
AVAILABLE="${AVAILABLE:-0}"

if [ "$UPDATED" -ne "$INITIAL_REPLICAS" ] ||
   [ "$AVAILABLE" -ne "$INITIAL_REPLICAS" ]; then
    echo
    echo "[ERROR] Deployment não está totalmente estável."
    echo "Resolve o rollout atual antes de executar este teste."
    exit 1
fi

echo "[PASS] Deployment inicialmente estável."
PASS=$((PASS + 1))

echo
echo "3) Validação da estratégia RollingUpdate"

STRATEGY=$(get_field '{.spec.strategy.type}')
MAX_UNAVAILABLE=$(get_field '{.spec.strategy.rollingUpdate.maxUnavailable}')
MAX_SURGE=$(get_field '{.spec.strategy.rollingUpdate.maxSurge}')

check "Tipo de estratégia" "RollingUpdate" "$STRATEGY"

echo "maxUnavailable: ${MAX_UNAVAILABLE:-25%}"
echo "maxSurge: ${MAX_SURGE:-25%}"

echo
echo "4) Verificação do HPA"

kubectl describe hpa "$HPA" -n "$NS"

CPU_METRIC=$(kubectl get hpa "$HPA" -n "$NS" \
    -o jsonpath='{.status.currentMetrics[?(@.resource.name=="cpu")].resource.current.averageUtilization}')

if [ -n "$CPU_METRIC" ]; then
    echo "[PASS] Métrica CPU disponível: ${CPU_METRIC}%"
    PASS=$((PASS + 1))
else
    warn "Métrica CPU indisponível neste momento."
fi

echo
echo "5) INICIAR ROLLING UPDATE"

echo "Comando: kubectl rollout restart deployment/$DEPLOY -n $NS"
echo "O HPA permanece ativo durante a operação."

kubectl rollout restart deployment "$DEPLOY" -n "$NS" || {
    echo "[ERROR] Não foi possível iniciar o Rolling Update."
    exit 1
}

ROLLOUT_STARTED=1

echo "[INFO] Rolling Update iniciado."

echo
echo "6) Monitorização do Rolling Update"

START=$(date +%s)
LAST_GENERATION=0
ROLLOUT_COMPLETED=0
AVAILABILITY_VIOLATIONS=0
SURGE_VIOLATIONS=0

while true; do
    NOW=$(date +%s)
    ELAPSED=$((NOW - START))

    if [ "$ELAPSED" -ge "$TIMEOUT" ]; then
        echo "[FAIL] Timeout: Rolling Update não terminou em ${TIMEOUT}s."
        FAIL=$((FAIL + 1))
        break
    fi

    snapshot "ROLLING UPDATE - ${ELAPSED}s"

    DESIRED=$(get_field '{.spec.replicas}')
    UPDATED=$(get_field '{.status.updatedReplicas}')
    READY=$(get_field '{.status.readyReplicas}')
    AVAILABLE=$(get_field '{.status.availableReplicas}')
    GENERATION=$(get_field '{.metadata.generation}')
    OBSERVED=$(get_field '{.status.observedGeneration}')

    DESIRED="${DESIRED:-0}"
    UPDATED="${UPDATED:-0}"
    READY="${READY:-0}"
    AVAILABLE="${AVAILABLE:-0}"
    GENERATION="${GENERATION:-0}"
    OBSERVED="${OBSERVED:-0}"

    UNAVAILABLE_LIMIT=$(resolve_percentage \
        "${MAX_UNAVAILABLE:-25%}" "$DESIRED" down)

    SURGE_LIMIT=$(resolve_percentage \
        "${MAX_SURGE:-25%}" "$DESIRED" up)

    REQUIRED_AVAILABLE=$((DESIRED - UNAVAILABLE_LIMIT))
    ALLOWED_TOTAL=$((DESIRED + SURGE_LIMIT))

    TOTAL=$(get_field '{.status.replicas}')
    TOTAL="${TOTAL:-0}"

    if [ "$AVAILABLE" -lt "$REQUIRED_AVAILABLE" ]; then
        AVAILABILITY_VIOLATIONS=$((AVAILABILITY_VIOLATIONS + 1))
    fi

    if [ "$TOTAL" -gt "$ALLOWED_TOTAL" ]; then
        SURGE_VIOLATIONS=$((SURGE_VIOLATIONS + 1))
    fi

    # Conclusão:
    # Todas as réplicas desejadas atualizadas, prontas e disponíveis.
    if [ "$OBSERVED" -ge "$GENERATION" ] &&
       [ "$UPDATED" -ge "$DESIRED" ] &&
       [ "$READY" -ge "$DESIRED" ] &&
       [ "$AVAILABLE" -ge "$DESIRED" ]; then

        ROLLOUT_COMPLETED=1
        echo
        echo "[PASS] Todas as réplicas estão atualizadas e disponíveis."
        break
    fi

    sleep "$INTERVAL"
done

echo
echo "7) Resultado do Rolling Update"

if [ "$ROLLOUT_COMPLETED" -eq 1 ]; then
    kubectl rollout status deployment "$DEPLOY" \
        -n "$NS" --timeout=60s

    echo "[PASS] Rolling Update concluído."
    PASS=$((PASS + 1))
else
    echo "[FAIL] Rolling Update não foi concluído."
    echo "Consultar os eventos e logs para diagnóstico."
    FAIL=$((FAIL + 1))
fi

if [ "$AVAILABILITY_VIOLATIONS" -eq 0 ]; then
    echo "[PASS] Não foram observadas violações de maxUnavailable."
    PASS=$((PASS + 1))
else
    echo "[FAIL] Violações de disponibilidade observadas: $AVAILABILITY_VIOLATIONS"
    FAIL=$((FAIL + 1))
fi

if [ "$SURGE_VIOLATIONS" -eq 0 ]; then
    echo "[PASS] Não foram observadas violações de maxSurge."
    PASS=$((PASS + 1))
else
    echo "[FAIL] Violações de maxSurge observadas: $SURGE_VIOLATIONS"
    FAIL=$((FAIL + 1))
fi

echo
echo "8) Validação dos pods finais"

FINAL_REPLICAS=$(get_replicas)
FINAL_REPLICAS="${FINAL_REPLICAS:-0}"

FINAL_PODS=$(get_pod_names)

echo "Pods iniciais:"
echo "$INITIAL_PODS"

echo
echo "Pods finais:"
echo "$FINAL_PODS"

kubectl get pods -n "$NS" -l "app=$DEPLOY" -o wide

FINAL_READY=$(get_field '{.status.readyReplicas}')
FINAL_UPDATED=$(get_field '{.status.updatedReplicas}')
FINAL_AVAILABLE=$(get_field '{.status.availableReplicas}')

FINAL_READY="${FINAL_READY:-0}"
FINAL_UPDATED="${FINAL_UPDATED:-0}"
FINAL_AVAILABLE="${FINAL_AVAILABLE:-0}"

check "Todas as réplicas finais estão Ready" \
    "$FINAL_REPLICAS" "$FINAL_READY"

check "Todas as réplicas finais foram atualizadas" \
    "$FINAL_REPLICAS" "$FINAL_UPDATED"

check "Todas as réplicas finais estão Available" \
    "$FINAL_REPLICAS" "$FINAL_AVAILABLE"

# Verificar se os pods foram efetivamente substituídos.
if [ "$INITIAL_PODS" != "$FINAL_PODS" ]; then
    echo "[PASS] Os pods foram substituídos durante o Rolling Update."
    PASS=$((PASS + 1))
else
    echo "[FAIL] Não foi detetada substituição dos pods."
    FAIL=$((FAIL + 1))
fi

# Verificar restarts dos containers finais.
RESTARTS=$(kubectl get pods -n "$NS" \
    -l "app=$DEPLOY" \
    -o jsonpath='{range .items[*]}{range .status.containerStatuses[*]}{.restartCount}{"\n"}{end}{end}')

RESTART_ERRORS=0

while IFS= read -r value; do
    [ -z "$value" ] && continue

    if [ "$value" -gt 0 ]; then
        RESTART_ERRORS=$((RESTART_ERRORS + 1))
    fi
done <<< "$RESTARTS"

if [ "$RESTART_ERRORS" -eq 0 ]; then
    echo "[PASS] Nenhum container final apresenta reinícios."
    PASS=$((PASS + 1))
else
    echo "[WARN] Foram encontrados containers com reinícios."
    WARN=$((WARN + 1))
fi

echo
echo "9) Validação final dos limites do HPA"

HPA_FINAL_MIN=$(kubectl get hpa "$HPA" -n "$NS" \
    -o jsonpath='{.spec.minReplicas}')

HPA_FINAL_MAX=$(kubectl get hpa "$HPA" -n "$NS" \
    -o jsonpath='{.spec.maxReplicas}')

check "HPA manteve o mínimo configurado" \
    "$MIN_REPLICAS" "$HPA_FINAL_MIN"

check "HPA manteve o máximo configurado" \
    "$MAX_REPLICAS" "$HPA_FINAL_MAX"

if [ "$FINAL_REPLICAS" -ge "$HPA_FINAL_MIN" ] &&
   [ "$FINAL_REPLICAS" -le "$HPA_FINAL_MAX" ]; then
    echo "[PASS] Réplicas finais dentro dos limites do HPA."
    PASS=$((PASS + 1))
else
    echo "[FAIL] Réplicas finais fora dos limites do HPA."
    FAIL=$((FAIL + 1))
fi

echo
echo "10) Eventos Kubernetes"

kubectl describe deployment "$DEPLOY" -n "$NS"

echo
echo "Eventos relevantes:"
kubectl get events -n "$NS" \
    --sort-by='.lastTimestamp' \
    | grep -E "$DEPLOY|Unhealthy|Failed|SuccessfulCreate|SuccessfulDelete|ScalingReplicaSet" \
    || true

echo
echo "Estado final do HPA:"
kubectl describe hpa "$HPA" -n "$NS"

echo
echo "======================================================"
echo " RESULTADO FINAL"
echo "======================================================"

echo "Deployment:                 $DEPLOY"
echo "Namespace:                  $NS"
echo "Réplicas iniciais:          $INITIAL_REPLICAS"
echo "Réplicas finais:            $FINAL_REPLICAS"
echo "Mínimo HPA:                 $MIN_REPLICAS"
echo "Máximo HPA:                 $MAX_REPLICAS"
echo "Máximo de pods observados:  $MAX_TOTAL"
echo "Mínimo Available observado: $MIN_AVAILABLE"
echo "maxUnavailable:             ${MAX_UNAVAILABLE:-25%}"
echo "maxSurge:                   ${MAX_SURGE:-25%}"
echo "Violações de disponibilidade: $AVAILABILITY_VIOLATIONS"
echo "Violações de maxSurge:       $SURGE_VIOLATIONS"
echo
echo "PASS: $PASS"
echo "FAIL: $FAIL"
echo "WARN: $WARN"
echo

if [ "$FAIL" -eq 0 ] && [ "$ROLLOUT_COMPLETED" -eq 1 ]; then
    echo "[PASS] ROLLING UPDATE CONCLUÍDO SEM FALHAS."
else
    echo "[FAIL] ROLLING UPDATE COM FALHAS OU INCOMPLETO."
fi

LOG="$(cd "$(dirname "$0")" && pwd)/rolling-update-results-${TIMESTAMP}.txt"

echo
echo "Ficheiro de resultados: $LOG"
echo "Fim: $(date)"
echo "======================================================"

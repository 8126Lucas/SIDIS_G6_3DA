#!/usr/bin/env bash
# Uso: ./run-all.sh [--postman] [--java] [--resilience] [--sentinel] [--hpa] [--rolling] [--canary] [--failures]
#   --postman     run-postman.sh (cria dados nas bases de dados)
#   --java        run-java-tests.sh (modo http)
#   --resilience  test-resilience.sh (apaga um pod do aircraft-service)
#   --sentinel    test-redis-sentinel.sh (apaga o primary do Redis aircraft; precisa do ambiente completo)
#   --hpa         test-hpa.sh (carga de CPU; cerca de 10 min)
#   --rolling     test-rolling-update.sh (reinicia o maintenance-service)
#   --canary      test-canary.sh (altera a versão do flight-service; cerca de 10 min)
#   --failures    test-failure-participant.sh e test-failure-rabbitmq.sh (matam pods com Sagas em curso; cerca de 3 min)
# Os que alteram o cluster correm sempre no fim, pela ordem acima.
# Com values-local.yaml: EXPECTED_REPLICAS=1 ./run-all.sh
set -u
DIR="$(cd "$(dirname "$0")" && pwd)"

declare -A OPT
for a in "$@"; do
    case "$a" in
      --postman|--java|--resilience|--sentinel|--hpa|--rolling|--canary|--failures)
        OPT[${a#--}]=1
        ;;
      *)
        echo "Opção desconhecida: $a"
        exit 2
        ;;
    esac
done

RUN=(smoke-test.sh test-replicas.sh test-ingress.sh)
[ -n "${OPT[postman]:-}" ]    && RUN+=(run-postman.sh)
[ -n "${OPT[java]:-}" ]       && RUN+=(run-java-tests.sh)
[ -n "${OPT[resilience]:-}" ] && RUN+=(test-resilience.sh)
[ -n "${OPT[sentinel]:-}" ]   && RUN+=(test-redis-sentinel.sh)
[ -n "${OPT[hpa]:-}" ]        && RUN+=(test-hpa.sh)
[ -n "${OPT[rolling]:-}" ]    && RUN+=(test-rolling-update.sh)
[ -n "${OPT[canary]:-}" ]     && RUN+=(test-canary.sh)
[ -n "${OPT[failures]:-}" ]   && RUN+=(test-failure-participant.sh test-failure-rabbitmq.sh)

RESULTS=()
FAILED=0
for s in "${RUN[@]}"; do
  echo
  echo "================ $s ================"
  bash "$DIR/$s"
  rc=$?
  RESULTS+=("$s:$rc")
  if [ "$rc" -ne 0 ]; then FAILED=$((FAILED + 1)); fi
done

echo
echo "================ RESUMO ================"
for r in "${RESULTS[@]}"; do
  if [ "${r##*:}" -eq 0 ]; then echo "   OK     ${r%%:*}"; else echo "   FALHA  ${r%%:*}"; fi
done
exit "$FAILED"
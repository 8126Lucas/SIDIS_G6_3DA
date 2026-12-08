#!/usr/bin/env bash
# Corre os testes do cluster, um a um, e mostra um resumo no fim.
# Por omissão: smoke-test, test-replicas e test-ingress.
#
# Uso: ./run-all.sh [--resilience] [--postman] [--java]
#   --resilience  acrescenta test-resilience.sh (apaga um pod do aircraft-service)
#   --postman     acrescenta run-postman.sh (cria dados nas bases de dados)
#   --java        acrescenta run-java-tests.sh (modo http)
# Com values-local.yaml: EXPECTED_REPLICAS=1 ./run-all.sh
set -u
DIR="$(cd "$(dirname "$0")" && pwd)"

RUN=(smoke-test.sh test-replicas.sh test-ingress.sh)
for a in "$@"; do
  case "$a" in
    --resilience) RUN+=(test-resilience.sh) ;;
    --postman)    RUN+=(run-postman.sh) ;;
    --java)       RUN+=(run-java-tests.sh) ;;
    *) echo "Opção desconhecida: $a"; exit 2 ;;
  esac
done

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
#!/usr/bin/env bash
# Experiência de falha 1 (ticket #62): para um participante a meio de Sagas SFO.
#   one  (omissão)  apaga à força uma das instâncias; a outra continua a responder
#   all             escala o serviço para 0 durante 40 s; mostra o retry e o circuit breaker, e depois repõe-no
# No fim verifica que nenhuma Saga ficou pendurada, duplicada ou com reservas órfãs. Cria dados nas bases de dados.
# Uso: ./test-failure-participant.sh [one|all]
# Variáveis: PARTICIPANT=aircraft-service (one: também airport-service ou route-service), OUTAGE_SECONDS=40, BURST=40,
#            OUT_DIR=<raiz>/target/failure-experiments
set -u
source "$(dirname "$0")/lib.sh"
trap 'kill $(jobs -p) 2>/dev/null; stop_forwards' EXIT
require_cluster

start_forwards keycloak:8180 prometheus:9090 loki:3100
python3 "$TESTS_DIR/failure_experiments.py" participant "${1:-one}"

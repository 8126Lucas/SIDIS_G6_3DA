#!/usr/bin/env bash
# Experiência de falha 2, variante F1 (ticket #62): reinicia o RabbitMQ com pelo menos 10 Sagas SFO em curso.
#   restart (omissão)  kubectl rollout restart
#   kill               apaga o pod à força
#   outage             broker parado durante 100 s; mais do que as Sagas esperam, por isso há compensações por timeout
# No fim verifica que todas as Sagas terminaram, sem duplicados nem reservas órfãs. Cria dados nas bases de dados.
# Uso: ./test-failure-rabbitmq.sh [restart|kill|outage]
# Variáveis: OUTAGE_SECONDS=100, BURST=40, OUT_DIR=<raiz>/target/failure-experiments
set -u
source "$(dirname "$0")/lib.sh"
trap 'kill $(jobs -p) 2>/dev/null; stop_forwards' EXIT
require_cluster

start_forwards keycloak:8180 prometheus:9090 loki:3100
python3 "$TESTS_DIR/failure_experiments.py" rabbitmq "${1:-restart}"

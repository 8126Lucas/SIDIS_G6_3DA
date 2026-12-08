#!/usr/bin/env bash
# ./mvnw clean package verify com o cluster exposto em localhost (como o CI faz com processos locais).
#
# Uso: ./run-java-tests.sh [modo] [argumentos extra para o Maven]
#   http (omissão) : só os testes HTTP de ponta a ponta (classes *HttpTest), que chamam os gateways
#   all            : todos os testes. Os de repositório (@DataJpaTest) usam Postgres em localhost
#                    e, ligados às bases de dados vivas do cluster, misturam dados de teste com os do ambiente
#
# Tem --fail-at-end: um módulo com falhas não impede os restantes de correrem.
set -u
source "$(dirname "$0")/lib.sh"
trap stop_forwards EXIT
require_cluster
cd "$REPO_ROOT" || exit 1

MODE="${1:-http}"
[ $# -gt 0 ] && shift

BASE="keycloak:8180 api-gateway:7979 api-gateway-2:7980 discovery-node1:8761 discovery-node2:8762"
BASE="$BASE aircraft-service:8081 airport-service:8091 flight-service:8111 maintenance-service:8121 route-service:8131"
BASE="$BASE aircraft-service:10081 maintenance-service:10121 route-service:10131"

case "$MODE" in
  http)
    FORWARDS="$BASE"
    MVN_ARGS=(-Dtest='*HttpTest' -Dsurefire.failIfNoSpecifiedTests=false)
    ;;
  all)
    FORWARDS="$BASE postgresql:5432 rabbitmq:5672"
    MVN_ARGS=()
    ;;
  *)
    echo "Modo desconhecido: $MODE (usa http ou all)"
    exit 2
    ;;
esac

# shellcheck disable=SC2086
start_forwards $FORWARDS

export KEYCLOAK_ISSUER_URI="http://keycloak:8180/realms/aisafe"
if ! grep -q "keycloak" /etc/hosts; then
  echo "Aviso: falta '127.0.0.1 keycloak' em /etc/hosts (testes que validam o issuer dos tokens)"
fi

echo "A correr: ./mvnw -fae clean package verify ${MVN_ARGS[*]-} $*"
chmod +x mvnw
./mvnw -fae clean package verify ${MVN_ARGS[@]+"${MVN_ARGS[@]}"} "$@"
STATUS=$?

echo
echo "Classes de teste com falhas ou erros:"
FAILED=$(grep -lE "<<< (FAILURE|ERROR)" ./*/target/surefire-reports/*.txt 2>/dev/null)
if [ -n "$FAILED" ]; then
  echo "$FAILED" | sed 's#^\./#   #; s#/target/surefire-reports/# : #; s#\.txt$##'
else
  echo "   nenhuma"
fi

if [ "$STATUS" -ne 0 ]; then
  echo
  echo "Nota: 'clean' apagou os JARs. Antes de reconstruir as imagens corre: ./mvnw clean package -DskipTests"
fi
exit "$STATUS"
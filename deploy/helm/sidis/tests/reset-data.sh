#!/usr/bin/env bash
# Repõe os dados de teste: recria as bases de dados PostgreSQL dos serviços, limpa os Redis e reinicia
# os 5 serviços de negócio para voltarem a criar o esquema e os dados iniciais (bootstrap).
# Keycloak, Eureka, RabbitMQ, PostgreSQL e os gateways não são reiniciados.
#
#A coleção Postman e as classes Java *HttpTest escrevem dados e assumem uma base de dados só com os dados iniciais
#
# Uso: ./reset-data.sh [-y]      (-y dispensa a confirmação)
#   helm uninstall sidis -n sidis && kubectl -n sidis delete pvc --all && helm install sidis deploy/helm/sidis -n sidis
set -u
source "$(dirname "$0")/lib.sh"
require_cluster

BUSINESS="aircraft-service airport-service flight-service maintenance-service route-service"
DBS="aircraft_db airport_db flight_db maintenance_db route_db"
REDIS="aircraft airport flight maintenance route"

if [ "${1:-}" != "-y" ]; then
  read -r -p "Isto apaga TODOS os dados das bases de dados e dos Redis do namespace $NS. Continuar? [s/N] " ans
  case "$ans" in s | S | y | Y) ;; *) echo "Cancelado."; exit 1 ;; esac
fi

echo "1) A guardar as réplicas atuais e a parar os serviços de negócio"
declare -A REPLICAS
for d in $BUSINESS; do
  REPLICAS[$d]=$(kubectl -n "$NS" get deploy "$d" -o jsonpath='{.spec.replicas}')
  kubectl -n "$NS" scale deploy "$d" --replicas=0 >/dev/null
done
kubectl -n "$NS" wait --for=delete pod -l "app in ($(echo $BUSINESS | tr ' ' ','))" --timeout=180s >/dev/null 2>&1 || true

echo "2) A recriar as bases de dados PostgreSQL"
for db in $DBS; do
  if ! kubectl -n "$NS" exec postgresql-0 -- \
      psql -U "$DB_USERNAME" -d postgres -v ON_ERROR_STOP=1 \
      -c "DROP DATABASE IF EXISTS $db WITH (FORCE);" \
      -c "CREATE DATABASE $db;" >/dev/null; then
    echo "   falhou em $db; os serviços ficam parados (repõe com: helm upgrade sidis deploy/helm/sidis -n $NS)"
    exit 1
  fi
  echo "   $db recriada"
done

echo "3) A limpar os Redis"
for r in $REDIS; do
  n=$(kubectl -n "$NS" get sts "redis-ha-$r" -o jsonpath='{.spec.replicas}' 2>/dev/null)
  for i in $(seq 0 $(( ${n:-1} - 1 ))); do
    if kubectl -n "$NS" exec "redis-ha-$r-$i" -- redis-cli flushall >/dev/null 2>&1; then
      echo "   redis-ha-$r-$i limpo"
    else
      echo "   aviso: não consegui limpar redis-ha-$r-$i"
    fi
  done
done

echo "4) A repor as réplicas e a esperar pelos serviços"
for d in $BUSINESS; do
  kubectl -n "$NS" scale deploy "$d" --replicas="${REPLICAS[$d]:-1}" >/dev/null
done
for d in $BUSINESS; do
  if ! kubectl -n "$NS" rollout status deploy "$d" --timeout=600s >/dev/null; then
    echo "   $d não ficou pronto a tempo"
    exit 1
  fi
  echo "   $d pronto"
done

echo "5) A esperar que o RabbitMQ entregue os eventos iniciais"
for i in $(seq 1 40); do
  pending=$(kubectl -n "$NS" exec deploy/rabbitmq -- rabbitmqctl list_queues -q messages 2>/dev/null \
    | awk '{ s += $1 } END { print s + 0 }')
  if [ "${pending:-1}" -eq 0 ]; then break; fi
  sleep 3
done
echo "   a aguardar 20 s pela cache do Eureka dos gateways"
sleep 20

echo "Dados repostos."

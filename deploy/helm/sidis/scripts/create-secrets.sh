#!/usr/bin/env bash
# =====================================================================================
# Cria/atualiza os Secrets do Kubernetes que o chart Helm espera,
# a partir das variáveis do .env e dos certificados existentes em pki/out/.
#
# Uso (na raiz do repositório):
#   bash pki/generate-certs.sh
#   bash deploy/helm/sidis/scripts/create-secrets.sh
#   helm upgrade --install sidis deploy/helm/sidis -n sidis \
#     -f deploy/helm/sidis/values-local.yaml
#
# IMPORTANTE:
# - Não copiar o .env, certificados ou chaves privadas para o Git.
# - Não copiar pki/out/ca/ca.key para Kubernetes.
# - Todas as réplicas do api-gateway reutilizam o Secret api-gateway-pki.
# - Os Secrets são criados antes do deployment Helm; o chart apenas os consome.
# =====================================================================================

set -euo pipefail

cd "$(git rev-parse --show-toplevel)"

NS="${K8S_NAMESPACE:-sidis}"
OUT="pki/out"

# ---------------------------------------------------------------------
# Carregar variáveis do .env
# ---------------------------------------------------------------------

if [[ ! -f .env ]]; then
  echo "ERRO: .env não existe (copiar de .env.example e preencher)." >&2
  exit 1
fi

set -a
# shellcheck disable=SC1090
source <(sed 's/\r$//' .env)
set +a

# ---------------------------------------------------------------------
# Validar todas as variáveis obrigatórias antes de criar Secrets
# ---------------------------------------------------------------------

REQUIRED_VARS=(
  GF_SECURITY_USER
  GF_SECURITY_PASSWORD
  PKI_STORE_PASSWORD
  DB_USERNAME
  DB_PASSWORD
  RABBITMQ_USERNAME
  RABBITMQ_PASSWORD
  RABBITMQ_ERLANG_COOKIE
  KEYCLOAK_ADMIN_USER
  KEYCLOAK_ADMIN_PASSWORD
  AIRCRAFT_SERVICE_CLIENT_SECRET
  AIRPORT_SERVICE_CLIENT_SECRET
  FLIGHT_SERVICE_CLIENT_SECRET
  MAINTENANCE_SERVICE_CLIENT_SECRET
  ROUTE_SERVICE_CLIENT_SECRET
  AISAFE_ADMIN_PASSWORD
  AISAFE_PLANNER_PASSWORD
  AISAFE_ENGINEER_PASSWORD
  AISAFE_AUDITOR_PASSWORD
)

for v in "${REQUIRED_VARS[@]}"; do
  if [[ -z "${!v:-}" ]]; then
    echo "ERRO: $v não está definida ou está vazia no .env" >&2
    exit 1
  fi
done

# ---------------------------------------------------------------------
# Validar certificados gerados pela PKI
# ---------------------------------------------------------------------

REQUIRED_FILES=(
  "$OUT/truststore.p12"
  "$OUT/ca/ca.crt"

  # Gateway
  "$OUT/api-gateway/keystore.p12"
  "$OUT/api-gateway/api-gateway.crt"

  # RabbitMQ
  "$OUT/rabbitmq/rabbitmq.crt"
  "$OUT/rabbitmq/rabbitmq.key"

  # Prometheus
  "$OUT/prometheus/prometheus.crt"
  "$OUT/prometheus/prometheus.key"

  # Grafana
  "$OUT/grafana/grafana.crt"
  "$OUT/grafana/grafana.key"
)

for s in aircraft-service airport-service flight-service maintenance-service route-service; do
  REQUIRED_FILES+=("$OUT/$s/keystore.p12")
done

for f in "${REQUIRED_FILES[@]}"; do
  if [[ ! -f "$f" ]]; then
    echo "ERRO: falta $f (correr: bash pki/generate-certs.sh)" >&2
    exit 1
  fi
done

# ---------------------------------------------------------------------
# Verificar se os certificados Java são válidos e assinados pela CA
# ---------------------------------------------------------------------

for s in api-gateway aircraft-service airport-service flight-service maintenance-service route-service; do
  if ! keytool -list \
    -keystore "$OUT/$s/keystore.p12" \
    -storetype PKCS12 \
    -storepass "$PKI_STORE_PASSWORD" \
    >/dev/null 2>&1; then
    echo "ERRO: keystore inválido ou password incorreta: $OUT/$s/keystore.p12" >&2
    exit 1
  fi
done

# ---------------------------------------------------------------------
# Preparar namespace e função para aplicar Secrets
# ---------------------------------------------------------------------

kubectl get namespace "$NS" >/dev/null 2>&1 || kubectl create namespace "$NS"

apply() {
  kubectl -n "$NS" apply -f -
}

# ---------------------------------------------------------------------
# Password dos keystores/truststore Java
# Lida pelas aplicações através de PKI_STORE_PASSWORD.
# ---------------------------------------------------------------------

kubectl -n "$NS" create secret generic pki-password \
  --from-literal=PKI_STORE_PASSWORD="$PKI_STORE_PASSWORD" \
  --dry-run=client -o yaml | apply

# ---------------------------------------------------------------------
# Keystore (identidade do serviço) + truststore (CA) por serviço Java.
# Todas as réplicas do gateway partilham api-gateway-pki.
# ---------------------------------------------------------------------

for s in api-gateway aircraft-service airport-service flight-service maintenance-service route-service; do
  kubectl -n "$NS" create secret generic "$s-pki" \
    --from-file=keystore.p12="$OUT/$s/keystore.p12" \
    --from-file=truststore.p12="$OUT/truststore.p12" \
    --dry-run=client -o yaml | apply
done

# ---------------------------------------------------------------------
# RabbitMQ: certificados PEM montados em /etc/rabbitmq/pki.
# A chave privada da CA (ca.key) nunca é incluída neste Secret.
# ---------------------------------------------------------------------

kubectl -n "$NS" create secret generic rabbitmq-pki \
  --from-file=ca.crt="$OUT/ca/ca.crt" \
  --from-file=rabbitmq.crt="$OUT/rabbitmq/rabbitmq.crt" \
  --from-file=rabbitmq.key="$OUT/rabbitmq/rabbitmq.key" \
  --dry-run=client -o yaml | apply

# ---------------------------------------------------------------------
# Prometheus: certificado PEM montado em /etc/prometheus/pki.
# Usado como cliente mTLS (scrape dos serviços) e como servidor HTTPS
# (--web.config.file).
# A chave privada da CA (ca.key) nunca é incluída neste Secret.
# ---------------------------------------------------------------------

kubectl -n "$NS" create secret generic prometheus-pki \
  --from-file=ca.crt="$OUT/ca/ca.crt" \
  --from-file=prometheus.crt="$OUT/prometheus/prometheus.crt" \
  --from-file=prometheus.key="$OUT/prometheus/prometheus.key" \
  --dry-run=client -o yaml | apply

# ---------------------------------------------------------------------
# Grafana: certificado servidor PEM montado em /etc/grafana/pki (HTTPS).
# O ca.crt é usado (SSL_CERT_FILE) para confiar no Prometheus.
# A chave privada da CA (ca.key) nunca é incluída neste Secret.
# ---------------------------------------------------------------------

kubectl -n "$NS" create secret generic grafana-pki \
  --from-file=ca.crt="$OUT/ca/ca.crt" \
  --from-file=grafana.crt="$OUT/grafana/grafana.crt" \
  --from-file=grafana.key="$OUT/grafana/grafana.key" \
  --dry-run=client -o yaml | apply

# ---------------------------------------------------------------------
# Credenciais da base de dados:
# - DB_USERNAME / DB_PASSWORD: utilizadas pelos serviços Spring.
# - SPRING_DATASOURCE_USERNAME / POSTGRES_PASSWORD: utilizadas pelo
#   PostgreSQL através das variáveis POSTGRES_USER / POSTGRES_PASSWORD.
# ---------------------------------------------------------------------

kubectl -n "$NS" create secret generic database-secret \
  --from-literal=DB_USERNAME="$DB_USERNAME" \
  --from-literal=DB_PASSWORD="$DB_PASSWORD" \
  --from-literal=SPRING_DATASOURCE_USERNAME="$DB_USERNAME" \
  --from-literal=POSTGRES_PASSWORD="$DB_PASSWORD" \
  --dry-run=client -o yaml | apply

# ---------------------------------------------------------------------
# Credenciais do RabbitMQ e Erlang cookie.
# Consumidas pelo broker e pelos serviços que comunicam com o RabbitMQ.
# ---------------------------------------------------------------------

kubectl -n "$NS" create secret generic rabbitmq-secret \
  --from-literal=RABBITMQ_USERNAME="$RABBITMQ_USERNAME" \
  --from-literal=RABBITMQ_PASSWORD="$RABBITMQ_PASSWORD" \
  --from-literal=RABBITMQ_ERLANG_COOKIE="$RABBITMQ_ERLANG_COOKIE" \
  --dry-run=client -o yaml | apply

# ---------------------------------------------------------------------
# Credenciais da aplicação:
# - KC_BOOTSTRAP_ADMIN_USERNAME / PASSWORD: administrador inicial Keycloak.
# - *_SERVICE_CLIENT_SECRET: credenciais dos clientes OAuth2.
# - AISAFE_*_PASSWORD: credenciais das contas AISAFE.
#
# Os nomes KC_BOOTSTRAP_* são os esperados pelo Keycloak 26.
# No .env mantemos KEYCLOAK_ADMIN_USER e KEYCLOAK_ADMIN_PASSWORD.
# ---------------------------------------------------------------------

kubectl -n "$NS" create secret generic application-secret \
  --from-literal=KC_BOOTSTRAP_ADMIN_USERNAME="$KEYCLOAK_ADMIN_USER" \
  --from-literal=KC_BOOTSTRAP_ADMIN_PASSWORD="$KEYCLOAK_ADMIN_PASSWORD" \
  --from-literal=AIRCRAFT_SERVICE_CLIENT_SECRET="$AIRCRAFT_SERVICE_CLIENT_SECRET" \
  --from-literal=AIRPORT_SERVICE_CLIENT_SECRET="$AIRPORT_SERVICE_CLIENT_SECRET" \
  --from-literal=FLIGHT_SERVICE_CLIENT_SECRET="$FLIGHT_SERVICE_CLIENT_SECRET" \
  --from-literal=MAINTENANCE_SERVICE_CLIENT_SECRET="$MAINTENANCE_SERVICE_CLIENT_SECRET" \
  --from-literal=ROUTE_SERVICE_CLIENT_SECRET="$ROUTE_SERVICE_CLIENT_SECRET" \
  --from-literal=AISAFE_ADMIN_PASSWORD="$AISAFE_ADMIN_PASSWORD" \
  --from-literal=AISAFE_PLANNER_PASSWORD="$AISAFE_PLANNER_PASSWORD" \
  --from-literal=AISAFE_ENGINEER_PASSWORD="$AISAFE_ENGINEER_PASSWORD" \
  --from-literal=AISAFE_AUDITOR_PASSWORD="$AISAFE_AUDITOR_PASSWORD" \
  --dry-run=client -o yaml | apply

# ---------------------------------------------------------------------
# Credenciais de administração do Grafana.
# ---------------------------------------------------------------------

kubectl -n "$NS" create secret generic grafana-secret \
  --from-literal=GF_SECURITY_ADMIN_USER="$GF_SECURITY_USER" \
  --from-literal=GF_SECURITY_ADMIN_PASSWORD="$GF_SECURITY_PASSWORD" \
  --dry-run=client -o yaml | apply

# ---------------------------------------------------------------------
# Resumo: mostrar apenas os nomes dos Secrets, nunca os seus valores.
# ---------------------------------------------------------------------

echo
echo ">> Secrets criados/atualizados no namespace '$NS':"

kubectl -n "$NS" get secrets \
  pki-password \
  database-secret \
  rabbitmq-secret \
  application-secret \
  rabbitmq-pki \
  prometheus-pki \
  grafana-pki \
  api-gateway-pki \
  aircraft-service-pki \
  airport-service-pki \
  flight-service-pki \
  maintenance-service-pki \
  route-service-pki \
  grafana-secret

echo
echo ">> Concluído. Os Secrets estão disponíveis para o chart Helm."
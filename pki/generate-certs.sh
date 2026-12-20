#!/usr/bin/env bash
# =====================================================================================
# CA privada do grupo + um certificado por componente
# (mTLS interno, TLS do RabbitMQ e HTTPS do Prometheus e do Grafana)
#
# Uso:   ./pki/generate-certs.sh            (gera só o que ainda não existe)
#        ./pki/generate-certs.sh --force    (apaga pki/out e gera tudo de novo, CA incluída)
#
# Lê do .env da raiz do repositório:
#   PKI_STORE_PASSWORD   password dos keystores/truststore PKCS12 (obrigatória)
#   IP_PC1..IP_PC5       IPs dos PCs, incluídos nos SANs (os serviços falam entre si por IP via Eureka)
#
# Saída (pki/out/, ignorada pelo Git):
#   ca/ca.crt, ca/ca.key                         CA privada (a chave da CA nunca sai desta máquina)
#   truststore.p12                               só o certificado da CA (para todos os componentes Java)
#   <componente>/<componente>.crt|.key           certificado e chave em PEM (RabbitMQ, Prometheus, Grafana, ...)
#   <componente>/keystore.p12                    chave + certificado + cadeia (só serviços Java)
# =====================================================================================
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="$ROOT_DIR/pki/out"
ENV_FILE="$ROOT_DIR/.env"

CA_DAYS=1825      # 5 anos
LEAF_DAYS=365     # 1 ano
K8S_NAMESPACE="${K8S_NAMESPACE:-sidis}"

# Componentes: nome | papel (both = servidor e cliente mTLS, server = só servidor TLS, client = só cliente mTLS)
# O Prometheus é "both": servidor HTTPS (UI/API) e cliente mTLS (scrape dos serviços Java).
COMPONENTS=(
  "api-gateway|both"
  "aircraft-service|both"
  "airport-service|both"
  "flight-service|both"
  "maintenance-service|both"
  "route-service|both"
  "rabbitmq|server"
  "prometheus|both"
  "grafana|server"
)

# Componentes que usam só os PEM (sem keystore.p12), mesmo que o papel seja "both"
PEM_ONLY=" rabbitmq prometheus grafana "

# Nº de réplicas no docker-compose (nomes dos contentores <nome>-1..N entram nos SANs)
MAX_REPLICAS=3

# Git Bash no Windows converteria o subject "/CN=..." num caminho: excluí-lo da conversão
# (sem efeito em Linux/macOS)
export MSYS2_ARG_CONV_EXCL="/CN="

if [[ "${1:-}" == "--force" ]]; then
  rm -rf "$OUT_DIR"
fi

if [[ -f "$ENV_FILE" ]]; then
  set -a
  # shellcheck disable=SC1090
  source <(sed 's/\r$//' "$ENV_FILE")
  set +a
fi

if [[ -z "${PKI_STORE_PASSWORD:-}" ]]; then
  echo "ERRO: PKI_STORE_PASSWORD não está definida (.env ou ambiente)." >&2
  exit 1
fi
if (( ${#PKI_STORE_PASSWORD} < 6 )); then
  echo "ERRO: PKI_STORE_PASSWORD tem de ter pelo menos 6 caracteres (exigência do keytool)." >&2
  exit 1
fi

mkdir -p "$OUT_DIR/ca"

# ---------------------------------------------------------------- CA
if [[ ! -f "$OUT_DIR/ca/ca.key" ]]; then
  echo ">> A gerar a CA privada (validade ${CA_DAYS} dias)"
  openssl genrsa -out "$OUT_DIR/ca/ca.key" 4096 2>/dev/null
  openssl req -x509 -new -sha256 -days "$CA_DAYS" \
    -key "$OUT_DIR/ca/ca.key" \
    -subj "/CN=SIDIS G6 3DA Internal CA/O=SIDIS G6 3DA" \
    -addext "basicConstraints=critical,CA:TRUE,pathlen:0" \
    -addext "keyUsage=critical,keyCertSign,cRLSign" \
    -addext "subjectKeyIdentifier=hash" \
    -out "$OUT_DIR/ca/ca.crt"
else
  echo ">> CA já existe, reutilizada"
fi

# ---------------------------------------------------------------- truststore
rm -f "$OUT_DIR/truststore.p12"
keytool -importcert -noprompt -alias sidis-ca \
  -file "$OUT_DIR/ca/ca.crt" \
  -keystore "$OUT_DIR/truststore.p12" -storetype PKCS12 \
  -storepass "$PKI_STORE_PASSWORD" >/dev/null

# ---------------------------------------------------------------- SANs
build_sans() {
  local name="$1" sans="" i
  sans="DNS:${name},DNS:localhost"
  for ((i = 1; i <= MAX_REPLICAS; i++)); do
    sans+=",DNS:${name}-${i}"
  done
  # Nomes dos Services Kubernetes
  sans+=",DNS:${name}.${K8S_NAMESPACE},DNS:${name}.${K8S_NAMESPACE}.svc,DNS:${name}.${K8S_NAMESPACE}.svc.cluster.local"
  sans+=",IP:127.0.0.1"
  for ip in "${IP_PC1:-}" "${IP_PC2:-}" "${IP_PC3:-}" "${IP_PC4:-}" "${IP_PC5:-}"; do
    [[ -n "$ip" && ",$sans," != *",IP:${ip},"* ]] && sans+=",IP:${ip}"
  done
  echo "$sans"
}

eku_for_role() {
  case "$1" in
    both)   echo "serverAuth,clientAuth" ;;
    server) echo "serverAuth" ;;
    client) echo "clientAuth" ;;
    *) echo "papel desconhecido: $1" >&2; exit 1 ;;
  esac
}

# ---------------------------------------------------------------- certificados
for entry in "${COMPONENTS[@]}"; do
  name="${entry%%|*}"
  role="${entry##*|}"
  dir="$OUT_DIR/$name"

  if [[ -f "$dir/$name.crt" ]]; then
    echo ">> $name: certificado já existe, ignorado (usar --force para regenerar)"
    continue
  fi

  echo ">> $name ($role): a gerar certificado (validade ${LEAF_DAYS} dias)"
  mkdir -p "$dir"
  sans="$(build_sans "$name")"
  ext_file="$dir/ext.cnf"
  {
    echo "basicConstraints=critical,CA:FALSE"
    echo "keyUsage=critical,digitalSignature,keyEncipherment"
    echo "extendedKeyUsage=$(eku_for_role "$role")"
    echo "subjectAltName=${sans}"
    echo "authorityKeyIdentifier=keyid"
    echo "subjectKeyIdentifier=hash"
  } > "$ext_file"

  openssl genrsa -out "$dir/$name.key" 2048 2>/dev/null
  openssl req -new -sha256 -key "$dir/$name.key" \
    -subj "/CN=${name}/O=SIDIS G6 3DA" -out "$dir/$name.csr"
  openssl x509 -req -sha256 -days "$LEAF_DAYS" \
    -in "$dir/$name.csr" -CA "$OUT_DIR/ca/ca.crt" -CAkey "$OUT_DIR/ca/ca.key" \
    -CAcreateserial -extfile "$ext_file" -out "$dir/$name.crt" 2>/dev/null

  # Keystore PKCS12 (chave + certificado + CA) só para os serviços Java (RabbitMQ, Prometheus e Grafana usam os PEM)
  if [[ "$role" == "both" && "$PEM_ONLY" != *" $name "* ]]; then
    openssl pkcs12 -export -name "$name" \
      -inkey "$dir/$name.key" -in "$dir/$name.crt" -certfile "$OUT_DIR/ca/ca.crt" \
      -passout "pass:$PKI_STORE_PASSWORD" -out "$dir/keystore.p12"
  fi

  # RabbitMQ, Prometheus e Grafana correm com outro utilizador dentro do contentor e leem a chave PEM montada
  if [[ "$PEM_ONLY" == *" $name "* ]]; then
    chmod 644 "$dir/$name.key"
  fi

  rm -f "$dir/$name.csr" "$ext_file"
done

rm -f "$OUT_DIR/ca/ca.srl"

# ---------------------------------------------------------------- verificação
echo ">> Verificação da cadeia:"
for entry in "${COMPONENTS[@]}"; do
  name="${entry%%|*}"
  openssl verify -CAfile "$OUT_DIR/ca/ca.crt" "$OUT_DIR/$name/$name.crt"
done
echo ">> Concluído: $OUT_DIR"
#!/usr/bin/env bash
# Prepara o acesso ao cluster k3d e executa o comando recebido.
# Espera o kubeconfig do host em /tmp/kube-host (só leitura) e o repositório em /repo.
set -euo pipefail

CLUSTER="${CLUSTER:-sidis-local}"
LB="k3d-$CLUSTER-serverlb"

[ -s /tmp/kube-host ] || { echo "Falta o kubeconfig do host em /tmp/kube-host (-v <ficheiro>:/tmp/kube-host:ro)"; exit 2; }

# Contexto do cluster, com o API server pelo load balancer do k3d (nome resolvido na rede Docker)
export KUBECONFIG=/tmp/kubeconfig
kubectl --kubeconfig /tmp/kube-host config view --raw --minify --flatten --context "k3d-$CLUSTER" > "$KUBECONFIG"
chmod 600 "$KUBECONFIG"
CNAME="$(kubectl config view -o jsonpath='{.clusters[0].name}')"
kubectl config set-cluster "$CNAME" --server="https://$LB:6443" --insecure-skip-tls-verify=true >/dev/null

# Ingress: IP do load balancer (a 8443 é só do host; dentro da rede do cluster é a 443)
export INGRESS_IP="${INGRESS_IP:-$(getent hosts "$LB" | awk '{print $1; exit}')}"
export INGRESS_PORT="${INGRESS_PORT:-443}"
[ -n "$INGRESS_IP" ] || echo "Aviso: não resolvi $LB (o container está na rede k3d-$CLUSTER?)"

cd /repo/deploy/helm/sidis/tests
exec "$@"
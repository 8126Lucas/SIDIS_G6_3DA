#!/usr/bin/env bash
# Verifica as 2 réplicas, o registo no Eureka e a distribuição de carga.
# Uso: ./test-replicas.sh [password-do-planner]
set -u
NS=sidis
PASS="${1:-planner123}"
SERVICES="aircraft-service airport-service flight-service maintenance-service route-service api-gateway"

pkill -f "kubectl.*port-forward" 2>/dev/null; sleep 1
trap 'pkill -f "kubectl.*port-forward" 2>/dev/null' EXIT

echo "== 1) Réplicas (esperado 2/2) =="
kubectl -n $NS get deploy $SERVICES

echo; echo "== 2) Pods e nós =="
kubectl -n $NS get pods -l 'app in (aircraft-service,airport-service,flight-service,maintenance-service,route-service,api-gateway)' \
  -o custom-columns=POD:.metadata.name,ESTADO:.status.phase,NO:.spec.nodeName

for p in "discovery-node1 8761" "keycloak 8180" "api-gateway 7979" "prometheus 9090"; do
  read -r svc port <<< "$p"
  kubectl -n $NS port-forward svc/$svc $port:$port >/dev/null 2>&1 &
done
sleep 5

echo; echo "== 3) Instâncias no Eureka (esperado 2 por serviço) =="
curl -s -H "Accept: application/json" http://localhost:8761/eureka/apps | python3 -c '
import sys, json
apps = json.load(sys.stdin)["applications"]["application"]
for a in sorted(apps, key=lambda x: x["name"]):
    inst = a["instance"] if isinstance(a["instance"], list) else [a["instance"]]
    print("  %-22s %d instância(s): %s" % (a["name"], len(inst), ", ".join(i["ipAddr"] for i in inst)))
'

echo; echo "== 4) Distribuição de carga (40 pedidos via gateway) =="
TOKEN=$(curl -s -X POST http://localhost:8180/realms/aisafe/protocol/openid-connect/token \
  -d grant_type=password -d client_id=aisafe-web -d username=planner -d password="$PASS" \
  | python3 -c 'import sys,json; print(json.load(sys.stdin).get("access_token",""))')
[ -z "$TOKEN" ] && { echo "  sem token"; exit 1; }
for i in $(seq 1 40); do
  curl -sk -o /dev/null -H "Authorization: Bearer $TOKEN" https://localhost:7979/api/hangar/aircraft
done
echo "  a aguardar o scrape do Prometheus (20 s)..."; sleep 20
curl -s http://localhost:9090/api/v1/query \
  --data-urlencode 'query=sum by (pod) (http_server_requests_seconds_count{app="aircraft-service",uri!~"/actuator.*"})' \
  | python3 -c '
import sys, json
r = json.load(sys.stdin)["data"]["result"]
if not r: print("  sem dados ainda, repete em 30 s")
for x in sorted(r, key=lambda x: x["metric"].get("pod", "")):
    print("  %-38s %s pedidos" % (x["metric"].get("pod", "?"), x["value"][1]))
print("  Esperado: os dois pods com pedidos > 0")
'

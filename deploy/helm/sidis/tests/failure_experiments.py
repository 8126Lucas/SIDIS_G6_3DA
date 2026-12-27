"""Experiências de falha (ticket #62): injeta uma falha com Sagas SFO em curso e verifica o resultado.

Não correr diretamente: usar test-failure-participant.sh ou test-failure-rabbitmq.sh, que carregam o .env
e abrem os port-forwards (Keycloak 8180, Prometheus 9090, Loki 3100). Só usa a biblioteca padrão do Python.

    failure_experiments.py participant one|all
    failure_experiments.py rabbitmq restart|kill|outage
"""
import collections
import json
import os
import ssl
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import date, datetime, timedelta, timezone

NS = os.environ.get("NS", "sidis")
SERVICE = os.environ.get("PARTICIPANT", "aircraft-service")
OUTAGE = int(os.environ.get("OUTAGE_SECONDS", "0"))
BURST = int(os.environ.get("BURST", "40"))
CLIENTS = 20
MIN_IN_PROGRESS = 10  # variante F1: pelo menos 10 SFO em curso
BACK_LIMIT = 120  # segundos para voltar a responder depois de os pods ficarem Ready (cache do Eureka, deployment.md 11.1)
ROOT = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "../../../.."))
OUT = os.environ.get("OUT_DIR") or os.path.join(ROOT, "target", "failure-experiments")
GATEWAY = f"https://{os.environ.get('INGRESS_IP') or 'localhost'}:{os.environ.get('INGRESS_PORT') or '8443'}"
INSECURE = ssl._create_unverified_context()  # certificado da CA privada do grupo (como o curl -k dos outros testes)
FINAL = ("COMPLETED", "REJECTED")

sys.stdout.reconfigure(encoding="utf-8")


def now():
    return datetime.now(timezone.utc)


def hhmmss(t):
    return t.strftime("%H:%M:%S.%f")[:-3] + "Z"


class Report:
    """Escreve no ecrã e no ficheiro de log, e conta as verificações."""

    def __init__(self, name):
        os.makedirs(OUT, exist_ok=True)
        self.base = os.path.join(OUT, f"{name}-{now():%Y%m%dT%H%M%SZ}")
        self.file = open(self.base + ".log", "w", encoding="utf-8", newline="\n")
        self.lock = threading.Lock()
        self.passed = self.failed = 0

    def line(self, text=""):
        with self.lock:
            print(text, flush=True)
            self.file.write(text + "\n")
            self.file.flush()

    def __call__(self, text):
        self.line(f"[{hhmmss(now())}] {text}")

    def check(self, description, good, detail=""):
        self.passed += good
        self.failed += not good
        self.line(f"   {'OK    ' if good else 'FALHA '} {description}" + (f" ({detail})" if detail != "" else ""))


def kubectl(*args):
    r = subprocess.run(["kubectl", "-n", NS, *args], capture_output=True, text=True, encoding="utf-8")
    if r.returncode:
        raise RuntimeError(f"kubectl {' '.join(args[:3])}: {r.stderr.strip()[:300]}")
    return r.stdout.strip()


def sql(db, query):
    out = kubectl("exec", "postgresql-0", "--", "psql", "-U", os.environ["DB_USERNAME"], "-d", db, "-At", "-F", "|", "-c", query)
    return [line.split("|") for line in out.splitlines() if line]


_tokens = {}


def token(user):
    value, expires = _tokens.get(user, (None, 0))
    if time.time() >= expires:
        data = urllib.parse.urlencode({"grant_type": "password", "client_id": "aisafe-web", "username": user,
                                       "password": os.environ[f"AISAFE_{user.upper()}_PASSWORD"]}).encode()
        url = "http://localhost:8180/realms/aisafe/protocol/openid-connect/token"
        value = json.load(urllib.request.urlopen(url, data, timeout=20))["access_token"]
        _tokens[user] = (value, time.time() + 200)  # duram 5 minutos
    return value


def call(method, path, user="planner", body=None, timeout=30):
    """(código HTTP, corpo, segundos). Código 0 = erro de ligação ou timeout do cliente."""
    req = urllib.request.Request(GATEWAY + path, method=method, data=json.dumps(body).encode() if body else None,
                                 headers={"Authorization": "Bearer " + token(user), "Content-Type": "application/json"})
    start = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=timeout, context=INSECURE) as r:
            code, raw = r.status, r.read()
    except urllib.error.HTTPError as e:
        code, raw = e.code, e.read()
    except Exception as e:
        return 0, f"{type(e).__name__}: {e}", time.perf_counter() - start
    try:
        return code, json.loads(raw), time.perf_counter() - start
    except ValueError:
        return code, raw.decode("utf-8", "replace"), time.perf_counter() - start


def prometheus(query):
    ctx = ssl.create_default_context(cafile=os.path.join(ROOT, "pki", "out", "ca", "ca.crt"))
    url = "https://localhost:9090/api/v1/query?" + urllib.parse.urlencode({"query": query})
    return json.load(urllib.request.urlopen(url, timeout=20, context=ctx))["data"]["result"]


def loki(query, start, end):
    url = "http://localhost:3100/loki/api/v1/query_range?" + urllib.parse.urlencode(
        {"query": query, "start": int(start.timestamp()) * 10**9, "end": int(end.timestamp()) * 10**9, "limit": 1000,
         "direction": "forward"})
    data = json.load(urllib.request.urlopen(url, timeout=30))["data"]["result"]
    return sorted({(int(t), s["stream"].get("service_name", "?"), s["stream"].get("trace_id", "-"), text)
                   for s in data for t, text in s["values"]})


# --------------------------------------------------------------------------------------------------------------
# Dados e tráfego
# --------------------------------------------------------------------------------------------------------------

class Bookings:
    """Aeronaves novas e horários livres, para a experiência se poder repetir sem SLOT_TAKEN nem TURNAROUND."""

    def __init__(self, log, aircraft=20):
        model = "FX-" + uuid.uuid4().hex[:8]
        code, body, _ = call("POST", "/api/catalog/model", "admin", {
            "modelName": model, "manufacturer": "Airbus", "modelImage": ["https://example.com/a320.jpg"],
            "specs": {"fuelCapacityLiters": 24210, "maximumRangeKm": 6150, "cruisingSpeedKph": 828,
                      "standardSeatingCapacity": 180}})
        assert code == 201, f"modelo não criado: {code} {body}"
        self.aircraft = []
        for _ in range(aircraft):
            reg = "F" + uuid.uuid4().hex[:8].upper()  # no máximo 10 caracteres (sfo_saga.aircraft_registration)
            code, body, _ = call("POST", "/api/hangar/aircraft", "planner", {
                "registrationNumber": reg, "modelName": model, "manufacturingDate": "2020-01-15",
                "totalOperationalHours": 1000, "totalFlightHours": 800, "availability": "AVAILABLE"})
            assert code == 201, f"aeronave não criada: {code} {body}"
            self.aircraft.append(reg)
        routes = call("GET", "/api/routes")[1]
        self.route = next(r["routeId"] for r in routes
                          if (r["originIataCode"], r["destinationIataCode"], r["status"]) == ("LIS", "MAD", "ACTIVE"))
        used = {row[0] for row in sql("airport_db", "select distinct departure::date from sfo_departure_slots")}
        day = date.today() + timedelta(days=30)
        while {str(day + timedelta(days=i)) for i in range(4)} & used:
            day += timedelta(days=4)
        self.day, self.next, self.lock = day, 0, threading.Lock()
        log(f"dados: {aircraft} aeronaves novas ({model}), rota {self.route} LIS-MAD, partidas a partir de {day}")

    def flight(self):
        """Voos de 1 h entre as 08:00 e as 19:20: cada aeronave voa de 2 em 2 horas e cada voo parte num minuto diferente."""
        with self.lock:
            i, self.next = self.next, self.next + 1
        n = len(self.aircraft)
        lap = i // n
        departure = datetime.combine(self.day, datetime.min.time()) + timedelta(days=lap // 6, hours=8 + 2 * (lap % 6), minutes=i % n)
        return {"routeId": self.route, "aircraftRegistrationNumber": self.aircraft[i % n],
                "scheduledDeparture": departure.isoformat(), "scheduledArrival": (departure + timedelta(hours=1)).isoformat()}


class Traffic:
    def __init__(self, bookings):
        self.bookings, self.requests, self.sagas = bookings, [], []
        self.pool, self.stop, self.threads = ThreadPoolExecutor(60), threading.Event(), []

    def schedule(self):
        t = now()
        code, body, seconds = call("POST", "/api/v3/flights", body=self.bookings.flight())
        self.requests.append((t, "POST", code, seconds))
        if code == 202:
            self.sagas.append(body["sagaId"])

    def read(self):
        t = now()
        code, _, seconds = call("GET", "/api/hangar/aircraft/" + self.bookings.aircraft[0], timeout=15)
        self.requests.append((t, "GET", code, seconds))

    def answering_since(self, start):
        """Instante a partir do qual tudo responde (últimos 10 GET e 5 POST bem sucedidos), ou None."""
        rows = sorted(r for r in list(self.requests) if r[0] >= start)
        since = []
        for flow, good, n in (("GET", 200, 10), ("POST", 202, 5)):
            codes = [(r[0], r[2] == good) for r in rows if r[1] == flow]
            if len(codes) < n or not all(ok for _, ok in codes[-n:]):
                return None
            bad = [i for i, (_, ok) in enumerate(codes) if not ok]
            since.append(codes[bad[-1] + 1][0] if bad else start)
        return max(since)

    def burst(self, n):
        clients = threading.Semaphore(CLIENTS)

        def limited():
            with clients:
                self.schedule()
        return [self.pool.submit(limited) for _ in range(n)]

    def every(self, seconds, action):
        def loop():
            while not self.stop.wait(seconds):
                self.pool.submit(action)
        self.threads.append(threading.Thread(target=loop))
        self.threads[-1].start()

    def finish(self):
        self.stop.set()
        [t.join() for t in self.threads]
        self.pool.shutdown(wait=True)


# --------------------------------------------------------------------------------------------------------------
# Observação e verificação
# --------------------------------------------------------------------------------------------------------------

def in_list(ids):
    return "(" + ",".join(f"'{i}'" for i in ids) + ")"


def ready_pods(app):
    pods = json.loads(kubectl("get", "pods", "-l", "app=" + app, "-o", "json"))["items"]
    return {p["metadata"]["name"] for p in pods if "deletionTimestamp" not in p["metadata"]
            and any(c["type"] == "Ready" and c["status"] == "True" for c in p["status"].get("conditions", []))}


def queues():
    out = kubectl("exec", "deploy/rabbitmq", "--", "rabbitmqctl", "-q", "list_queues", "name", "durable", "messages", "--formatter", "json")
    return json.loads(out[out.index("["):])


COUNTERS = {
    "saga_started": "sum(saga_started_total)",
    "saga_completed": "sum(saga_completed_total)",
    "saga_compensated": "sum(saga_compensated_total)",
    "retry com sucesso à 2.ª": 'sum(resilience4j_retry_calls_total{app="flight-service",kind="successful_with_retry"})',
    "retry esgotado": 'sum(resilience4j_retry_calls_total{app="flight-service",kind="failed_with_retry"})',
    "cortadas pelo circuit breaker": 'sum(resilience4j_circuitbreaker_not_permitted_calls_total{app="flight-service"})',
}


def counters():
    out = {}
    for name, query in COUNTERS.items():
        r = prometheus(query)
        out[name] = float(r[0]["value"][1]) if r else 0.0
    return out


def settle(log, bookings):
    """Estado estável: os circuit breakers do flight-service têm de estar todos fechados. Um que tenha ficado aberto de
    uma experiência anterior só fecha com chamadas novas, e até lá recusava pedidos que nada têm a ver com esta falha."""
    query = 'sum by (pod, name) (resilience4j_circuitbreaker_state{app="flight-service",state!="closed"}) > 0'
    for attempt in range(8):
        waiting = [f"{x['metric']['name']} em {x['metric']['pod']}" for x in prometheus(query)]
        if not waiting:
            log("estado estável: circuit breakers do flight-service fechados")
            return
        log(f"à espera de circuit breakers por fechar: {', '.join(waiting)}")
        for _ in range(30):  # chega às 5 réplicas; bastam 3 chamadas bem sucedidas em half-open para fechar
            call("POST", "/api/v3/flights", body=bookings.flight())
        time.sleep(17)  # scrape do Prometheus
    raise AssertionError("os circuit breakers do flight-service não fecharam")


def wait_sagas(log, traffic, fault, limit, step=lambda: None):
    """Espera que todas as Sagas aceites terminem. Devolve as que foram vistas em curso depois da falha."""
    seen, last = set(), None
    while (now() - fault).total_seconds() < limit:
        step()
        ids = list(traffic.sagas)
        rows = sql("flight_db", f"select saga_id, state from sfo_saga where saga_id in {in_list(ids)}")
        active = {r[0] for r in rows if r[1] not in FINAL}
        seen |= active
        summary = dict(sorted(collections.Counter(r[1] for r in rows).items()))
        pending = {k: v for k, v in summary.items() if k != "COMPLETED"}  # o tráfego contínuo só muda as COMPLETED
        if pending != last:
            log(f"T+{(now() - fault).total_seconds():5.1f}s  Sagas: {summary}")
            last = pending
        yield active, seen
        time.sleep(1)


def verify_sagas(log, ids, fault):
    """Consistência entre as três bases de dados, no fim da experiência."""
    ids_sql = in_list(ids)
    rows = sql("flight_db", f"""select s.saga_id, s.flight_id, s.state, coalesce(s.failure_reason, ''), s.attempts, f.flight_status,
        round(extract(epoch from s.updated_at - s.created_at)::numeric, 2),
        s.created_at <= '{fault.isoformat()}' and s.updated_at > '{fault.isoformat()}'
        from sfo_saga s left join company_flights f on f.flight_id = s.flight_id where s.saga_id in {ids_sql}""")
    slots = [r[0] for r in sql("airport_db", f"select saga_id from sfo_departure_slots where saga_id in {ids_sql}")]
    bookings = [r[0] for r in sql("aircraft_db", f"select saga_id from sfo_aircraft_bookings where saga_id in {ids_sql}")]
    twice = int(sql("airport_db", f"""select count(*) from sfo_departure_slots a join sfo_departure_slots b
        on a.origin = b.origin and a.departure = b.departure and a.saga_id < b.saga_id where a.saga_id in {ids_sql}""")[0][0])
    overlap = int(sql("aircraft_db", f"""select count(*) from sfo_aircraft_bookings a join sfo_aircraft_bookings b
        on a.registration = b.registration and a.saga_id < b.saga_id and a.window_start < b.window_end
        and b.window_start < a.window_end where a.saga_id in {ids_sql}""")[0][0])
    completed = {r[0] for r in rows if r[2] == "COMPLETED"}
    rejected = {r[0] for r in rows if r[2] == "REJECTED"}
    log.line(f"   estados finais: {dict(collections.Counter((r[2] + ' ' + r[3]).strip() for r in rows))}")
    durations = sorted(float(r[6]) for r in rows)
    log.line(f"   duração das Sagas: mediana {durations[len(durations) // 2]} s, máxima {durations[-1]} s")
    log.check("todas as Sagas aceites terminaram", len(completed) + len(rejected) == len(ids),
              f"{len(completed)} COMPLETED + {len(rejected)} REJECTED de {len(ids)}")
    log.check("voos coerentes com a Saga (COMPLETED = SCHEDULED, REJECTED = REJECTED)",
              all(r[5] == {"COMPLETED": "SCHEDULED", "REJECTED": "REJECTED"}.get(r[2]) for r in rows),
              dict(collections.Counter(r[5] for r in rows)))
    log.check("um voo diferente por Saga", len({r[1] for r in rows}) == len(ids))
    log.check("sem slots nem reservas de aeronave em duplicado", twice == 0 and overlap == 0, f"{twice} slots, {overlap} reservas")
    log.check("cada Saga COMPLETED tem o seu slot e a sua aeronave", completed <= set(slots) and completed <= set(bookings))
    orphans = (set(slots) | set(bookings)) - completed
    log.check("nenhuma Saga REJECTED ficou com slot ou aeronave", not orphans, f"{len(orphans)} órfãos {sorted(orphans)[:3]}")
    return rows


def verify_queues(log):
    qs = queues()
    dlq = [q for q in qs if q["name"].endswith(".dlq")]
    log.check("filas das Sagas duráveis", all(q["durable"] for q in qs if "sfo" in q["name"]), f"{sum('sfo' in q['name'] for q in qs)} filas")
    log.check("DLQ vazias", sum(q["messages"] for q in dlq) == 0, f"{len(dlq)} DLQ")


def evidence(log, ids, fault):
    """Passos de algumas Sagas no Loki, com os traceIds para abrir no Jaeger."""
    time.sleep(3)
    for i in ids[:2]:
        log.line(f"\n   Saga {i}")
        try:
            for t, service, trace, text in loki('{service_name=~".+"} |= "%s"' % i, fault - timedelta(seconds=30), now() + timedelta(seconds=5)):
                log.line(f"   {hhmmss(datetime.fromtimestamp(t / 1e9, timezone.utc))} {service:<17} trace={trace} {text.splitlines()[0][:150]}")
        except Exception as e:
            log.line(f"   Loki indisponível: {e}")


def http_summary(log, traffic, fault, recovered):
    for flow, good in (("GET", 200), ("POST", 202)):
        for phase, start, end in (("antes", None, fault), ("falha", fault, recovered), ("depois", recovered, None)):
            rows = [r for r in traffic.requests if r[1] == flow and (not start or r[0] >= start) and (not end or r[0] < end)]
            if rows:
                ms = sorted(r[3] * 1000 for r in rows)
                log.line(f"   {flow:<4} {phase:<6} {len(rows):4} pedidos, {sum(r[2] != good for r in rows):3} falhados  "
                         f"p50 {ms[len(ms) // 2]:.0f} ms  p95 {ms[int(len(ms) * .95)]:.0f} ms  códigos {dict(collections.Counter(r[2] for r in rows))}")


# --------------------------------------------------------------------------------------------------------------
# Experiência 1: paragem de um participante
# --------------------------------------------------------------------------------------------------------------

def participant(mode):
    log = Report(f"participant-{mode}")
    replicas = int(kubectl("get", "deploy", SERVICE, "-o", "jsonpath={.spec.replicas}"))
    log(f"EXPERIÊNCIA 1: {'uma instância' if mode == 'one' else 'todas as instâncias'} de {SERVICE} ({replicas} réplicas)")
    assert len(ready_pods(SERVICE)) == replicas >= 2, f"{SERVICE} precisa de 2 ou mais réplicas prontas"
    bookings = Bookings(log)
    settle(log, bookings)
    before = counters()
    traffic = Traffic(bookings)
    traffic.every(0.2, traffic.read)
    traffic.every(1, traffic.schedule)
    time.sleep(8)
    steady = list(traffic.requests)
    log(f"tráfego antes da falha: {len(steady)} pedidos, {sum(r[2] not in (200, 202) for r in steady)} falhados")

    old = ready_pods(SERVICE)
    victim = sorted(old)[0]
    base = len(traffic.sagas)
    futures = traffic.burst(BURST)
    while len(traffic.sagas) < base + MIN_IN_PROGRESS:
        time.sleep(0.01)
    fault = now()
    state = {"restored": mode == "one", "recovered": None, "back": None}
    try:
        if mode == "one":
            log(f"FALHA kubectl delete pod {victim} --grace-period=0 --force")
            kubectl("delete", "pod", victim, "--grace-period=0", "--force")
        else:
            log(f"FALHA kubectl scale deploy/{SERVICE} --replicas=0")
            kubectl("scale", "deploy/" + SERVICE, "--replicas=0")

        def step():
            if not state["restored"] and (now() - fault).total_seconds() > (OUTAGE or 40):
                log(f"REPOR kubectl scale deploy/{SERVICE} --replicas={replicas}")
                kubectl("scale", "deploy/" + SERVICE, f"--replicas={replicas}")
                state["restored"] = True
            if state["recovered"] is None and state["restored"]:
                ready = ready_pods(SERVICE)
                if len(ready) == replicas and (victim not in ready):
                    state["recovered"] = now()
                    log(f"RECUPERADO {replicas}/{replicas} Ready {(now() - fault).total_seconds():.1f} s depois da falha")

        for active, _ in wait_sagas(log, traffic, fault, 240, step):
            r = state["recovered"]
            if r and not traffic.stop.is_set():
                state["back"] = traffic.answering_since(r)
                after = (now() - r).total_seconds()
                if (state["back"] and after > 15) or after > BACK_LIMIT:
                    traffic.stop.set()  # a seguir espera-se só pelas últimas Sagas
            if traffic.stop.is_set() and not active and all(f.done() for f in futures):
                break
    finally:
        if not state["restored"]:
            kubectl("scale", "deploy/" + SERVICE, f"--replicas={replicas}")
        traffic.finish()
    time.sleep(17)  # scrape do Prometheus
    delta = {k: int(v - before[k]) for k, v in counters().items()}

    log.line("\nResultados")
    http_summary(log, traffic, fault, state["recovered"] or now())
    log.line(f"   contadores (diferença): {delta}")
    log.check(f"{SERVICE} recuperou as {replicas} réplicas", state["recovered"] is not None)
    rows = verify_sagas(log, traffic.sagas, fault)
    caught = [r[0] for r in rows if r[7] == "t"]
    log.check("havia Sagas em curso no momento da falha", len(caught) > 0, len(caught))
    if mode == "one":
        bad = sum(r[2] not in (200, 202) for r in traffic.requests)
        log.check("no máximo 1 % dos pedidos falharam", bad <= len(traffic.requests) * 0.01, f"{bad} de {len(traffic.requests)}")
    else:
        log.check("houve novas tentativas (retry)", delta["retry esgotado"] > 0, delta["retry esgotado"])
        log.check("o circuit breaker abriu e cortou chamadas", delta["cortadas pelo circuit breaker"] > 0, delta["cortadas pelo circuit breaker"])
    back = state["back"]
    log.check(f"voltou a responder a todos os pedidos até {BACK_LIMIT} s depois de Ready", back is not None,
              f"{(back - state['recovered']).total_seconds():.1f} s depois de Ready, {(back - fault).total_seconds():.1f} s depois da falha" if back else "")
    verify_queues(log)
    evidence(log, sorted(caught, key=lambda i: -float(next(r[6] for r in rows if r[0] == i))), fault)
    return log


# --------------------------------------------------------------------------------------------------------------
# Experiência 2 (F1): RabbitMQ reiniciado com Sagas em curso
# --------------------------------------------------------------------------------------------------------------

def rabbitmq(mode):
    log = Report(f"rabbitmq-{mode}")
    outage = OUTAGE or 100
    log(f"EXPERIÊNCIA 2 (F1): RabbitMQ, modo {mode}")
    old = ready_pods("rabbitmq")
    assert len(old) == 1, "o RabbitMQ tem de estar pronto antes da experiência"
    bookings = Bookings(log)
    settle(log, bookings)
    before = counters()
    traffic = Traffic(bookings)
    futures = traffic.burst(BURST)
    while len(traffic.sagas) < MIN_IN_PROGRESS:
        time.sleep(0.01)
    fault = now()
    state = {"restored": mode != "outage", "recovered": None, "late": []}
    try:
        command = {"restart": ("rollout", "restart", "deploy/rabbitmq"),
                   "kill": ("delete", "pod", *old, "--grace-period=0", "--force"),
                   "outage": ("scale", "deploy/rabbitmq", "--replicas=0")}[mode]
        log("FALHA kubectl " + " ".join(command))
        kubectl(*command)

        def step():
            elapsed = (now() - fault).total_seconds()
            if not state["late"] and elapsed > 6:
                state["late"] = [traffic.pool.submit(traffic.schedule) for _ in range(5)]
                log("5 pedidos novos com o broker em baixo")
            if not state["restored"] and elapsed > outage:
                log("REPOR kubectl scale deploy/rabbitmq --replicas=1")
                kubectl("scale", "deploy/rabbitmq", "--replicas=1")
                state["restored"] = True
            if state["recovered"] is None and ready_pods("rabbitmq") - old:
                state["recovered"] = now()
                log(f"RECUPERADO RabbitMQ Ready {(now() - fault).total_seconds():.1f} s depois da falha")

        seen, finished = set(), None
        for active, seen in wait_sagas(log, traffic, fault, 420, step):
            if state["recovered"] and state["late"] and not active and all(f.done() for f in futures + state["late"]):
                finished = now()
                break
    finally:
        if not state["restored"]:
            kubectl("scale", "deploy/rabbitmq", "--replicas=1")
        traffic.finish()
    time.sleep(17)
    delta = {k: int(v - before[k]) for k, v in counters().items()}

    log.line("\nResultados")
    http_summary(log, traffic, fault, state["recovered"] or now())
    if finished:
        log.line(f"   última Saga terminada {(finished - fault).total_seconds():.1f} s depois da falha")
    log.line(f"   contadores (diferença): {delta}")
    log.check("o RabbitMQ voltou a ficar pronto", state["recovered"] is not None)
    log.check(f"pelo menos {MIN_IN_PROGRESS} Sagas em curso apanhadas pela falha", len(seen) >= MIN_IN_PROGRESS, len(seen))
    log.check("todos os pedidos foram aceites (202)", all(r[2] == 202 for r in traffic.requests), f"{len(traffic.sagas)} de {len(traffic.requests)}")
    verify_sagas(log, traffic.sagas, fault)
    log.check("os contadores do Prometheus batem com os pedidos", delta["saga_started"] == len(traffic.sagas)
              and delta["saga_completed"] + delta["saga_compensated"] == len(traffic.sagas),
              f"{delta['saga_started']} = {delta['saga_completed']} + {delta['saga_compensated']}")
    verify_queues(log)
    evidence(log, sorted(seen), fault)
    return log


if __name__ == "__main__":
    modes = {"participant": (participant, ("one", "all")), "rabbitmq": (rabbitmq, ("restart", "kill", "outage"))}
    if len(sys.argv) != 3 or sys.argv[1] not in modes or sys.argv[2] not in modes[sys.argv[1]][1]:
        sys.exit(__doc__)
    try:
        report = modes[sys.argv[1]][0](sys.argv[2])
    except AssertionError as e:
        sys.exit(f"ERRO: {e}")
    report.line(f"\nResultado: {report.passed} OK, {report.failed} falhas\nLog: {report.base}.log")
    sys.exit(report.failed > 0)

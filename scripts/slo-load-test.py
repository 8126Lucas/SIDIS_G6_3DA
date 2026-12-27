#!/usr/bin/env python3
"""Gera carga, lê os SLIs no Prometheus e compara com os SLOs. Ver docs/slo.md."""
import json, os, ssl, sys, threading, time, urllib.error, urllib.parse, urllib.request
from collections import Counter
from datetime import datetime, timezone

SLO_AVAILABILITY = 0.99
SLO_LATENCY = 0.95
DURATION = int(os.getenv('DURATION', '120'))
WORKERS = int(os.getenv('WORKERS', '10'))
GATEWAY = 'https://localhost:7979'
PROMETHEUS = 'https://localhost:9090'
TARGETS = [GATEWAY + p for p in (
    '/api/hangar/aircraft', '/api/airports', '/api/routes', '/api/flights',
    '/api/maintenance/ongoing')] + ['http://localhost:8761/eureka/apps']
SERVICES = ['api-gateway', 'aircraft-service', 'airport-service', 'route-service',
            'flight-service', 'maintenance-service', 'discovery']
TLS = ssl.create_default_context(cafile='pki/out/ca/ca.crt')


def fetch(url, token=None, data=None):
    headers = {'Authorization': 'Bearer ' + token} if token else {}
    request = urllib.request.Request(url, data=data, headers=headers)
    with urllib.request.urlopen(request, context=TLS, timeout=15) as response:
        return response.status, response.read()


def get_token():
    form = urllib.parse.urlencode({'grant_type': 'password', 'client_id': 'aisafe-web', 'username': 'admin',
                                   'password': os.environ['AISAFE_ADMIN_PASSWORD']}).encode()
    body = fetch('http://localhost:8180/realms/aisafe/protocol/openid-connect/token', data=form)[1]
    return json.loads(body)['access_token']


def call(url, token):
    try:
        return fetch(url, token if url.startswith(GATEWAY) else None)[0]
    except urllib.error.HTTPError as error:
        return error.code
    except Exception:
        return 'erro de ligação'


def query(promql):
    body = fetch(PROMETHEUS + '/api/v1/query?' + urllib.parse.urlencode({'query': promql}))[1]
    return {r['metric']['job']: float(r['value'][1]) for r in json.loads(body)['data']['result']}


def main():
    token = [get_token()]
    for url in TARGETS:
        print(url, call(url, token[0]))
    time.sleep(20)

    statuses = {url: Counter() for url in TARGETS}
    start = time.time()

    def worker(offset):
        i = offset
        while time.time() - start < DURATION:
            url = TARGETS[i % len(TARGETS)]
            statuses[url][call(url, token[0])] += 1
            i += 1

    threads = [threading.Thread(target=worker, args=(n,)) for n in range(WORKERS)]
    print(f'Carga: {WORKERS} threads durante {DURATION} s')
    for thread in threads:
        thread.start()
    refreshed = start
    while any(thread.is_alive() for thread in threads):
        time.sleep(1)
        if time.time() - refreshed > 120:
            token[0], refreshed = get_token(), time.time()

    print('A esperar pela recolha do Prometheus (35 s)')
    time.sleep(35)
    window = f'{int(time.time() - start) + 5}s'
    selector = 'job=~"sidis-.*", uri!~"/actuator.*"'
    total = query(f'sum by (job) (increase(http_server_requests_seconds_count{{{selector}}}[{window}]))')
    errors = query(f'sum by (job) (increase(http_server_requests_seconds_count{{{selector}, status=~"5.."}}[{window}]))')
    fast = query(f'sum by (job) (increase(http_server_requests_seconds_bucket{{{selector}, le="0.5"}}[{window}]))')

    lines = [f'# Resultado do teste de carga ({datetime.now(timezone.utc):%Y-%m-%d %H:%M} UTC)', '',
             f'{WORKERS} threads durante {DURATION} s.', '',
             '| Serviço | Pedidos | Disponibilidade (>= 99%) | Até 500 ms (>= 95%) | Resultado |',
             '|---|---|---|---|---|']
    failed = False
    for service in SERVICES:
        job = 'sidis-' + service
        count = total.get(job, 0)
        if count <= 0:
            lines.append(f'| {service} | 0 | sem dados | sem dados | FALHA |')
            failed = True
            continue
        availability = 1 - errors.get(job, 0) / count
        latency = min(fast.get(job, 0) / count, 1.0)
        ok = availability >= SLO_AVAILABILITY and latency >= SLO_LATENCY
        failed = failed or not ok
        lines.append(f'| {service} | {count:.0f} | {availability:.2%} | {latency:.2%} | {"OK" if ok else "FALHA"} |')
    lines += ['', '## Respostas recebidas pelo gerador de carga', '']
    lines += [f'* `{url}`: {dict(counter)}' for url, counter in statuses.items()]

    report = '\n'.join(lines) + '\n'
    print(report)
    with open('docs/slo-results.md', 'w', encoding='utf-8') as out:
        out.write(report)
    sys.exit(1 if failed else 0)


if __name__ == '__main__':
    main()

# Resultado do teste de carga (2026-12-27 22:00 UTC)

10 threads durante 120 s.

| Serviço | Pedidos | Disponibilidade (>= 99%) | Até 500 ms (>= 95%) | Resultado |
|---|---|---|---|---|
| api-gateway | 2866 | 100.00% | 78.73% | FALHA |
| aircraft-service | 547 | 100.00% | 97.83% | OK |
| airport-service | 571 | 100.00% | 100.00% | OK |
| route-service | 568 | 100.00% | 100.00% | OK |
| flight-service | 568 | 100.00% | 0.00% | FALHA |
| maintenance-service | 580 | 100.00% | 95.17% | OK |
| discovery | 1328 | 100.00% | 100.00% | OK |

## Respostas recebidas pelo gerador de carga

* `https://localhost:7979/api/hangar/aircraft`: {200: 534}
* `https://localhost:7979/api/airports`: {200: 533}
* `https://localhost:7979/api/routes`: {200: 535}
* `https://localhost:7979/api/flights`: {200: 537}
* `https://localhost:7979/api/maintenance/ongoing`: {200: 531}
* `http://localhost:8761/eureka/apps`: {200: 532}

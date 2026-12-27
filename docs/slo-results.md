# Resultado do teste de carga (2026-12-27 14:55 UTC)

10 threads durante 120 s.

| Serviço | Pedidos | Disponibilidade (>= 99%) | Até 500 ms (>= 95%) | Resultado |
|---|---|---|---|---|
| api-gateway | 3491 | 100.00% | 99.54% | OK |
| aircraft-service | 684 | 100.00% | 100.00% | OK |
| airport-service | 668 | 100.00% | 100.00% | OK |
| route-service | 711 | 100.00% | 99.35% | OK |
| flight-service | 661 | 100.00% | 99.95% | OK |
| maintenance-service | 687 | 100.00% | 100.00% | OK |
| discovery | 1436 | 100.00% | 100.00% | OK |

## Respostas recebidas pelo gerador de carga

* `https://localhost:7979/api/hangar/aircraft`: {200: 655}
* `https://localhost:7979/api/airports`: {200: 655}
* `https://localhost:7979/api/routes`: {200: 656}
* `https://localhost:7979/api/flights`: {200: 654}
* `https://localhost:7979/api/maintenance/ongoing`: {200: 653}
* `http://localhost:8761/eureka/apps`: {200: 653}

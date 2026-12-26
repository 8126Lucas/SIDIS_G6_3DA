# Contratos entre serviços

O orquestrador da saga SFO é o `flight-service`. Os contratos desta pasta são a referência comum dos testes do produtor e do consumidor.

## T3: reserva da aeronave (RabbitMQ)

| Mensagem | Exchange | Routing key | Produtor → consumidor | Schema |
|---|---|---|---|---|
| Comando | `sfo.commands` | `aircraft.reserve` | flight-service → aircraft-service | `sfo-t3/command.schema.json` |
| Aceite | `sfo.replies` | `reply.aircraft.reserved` | aircraft-service → flight-service | `sfo-t3/reply.schema.json` |
| Rejeição | `sfo.replies` | `reply.aircraft.rejected` | aircraft-service → flight-service | `sfo-t3/reply.schema.json` |

| Campo | Tipo | Notas |
|---|---|---|
| `messageId` | UUID (texto) | Único por mensagem, para deduplicação. |
| `sagaId` | UUID (texto) | Correlação e idempotência. |
| `flightId` | inteiro | Igual no comando e na resposta. |
| `type` | texto | `RESERVE_AIRCRAFT`, `AIRCRAFT_RESERVED` ou `AIRCRAFT_REJECTED`. |
| `schemaVersion` | inteiro | `1`. |
| `principal` | texto ou `null` | Utilizador que iniciou a saga. |
| `occurredAt` | número ou texto | Serialização de `Instant` pelo conversor (segundos desde 1970). |
| `payload` | objeto | Ver abaixo. |

`payload` do comando: `registrationNumber`, `windowStart` e `windowEnd` (texto, data e hora local ISO-8601). `payload` da rejeição: `reason`, com `AIRCRAFT_UNAVAILABLE` ou `TURNAROUND`.

## HTTP

Leituras que o orquestrador faz antes do passo T1.

| Pedido | Produtor | Schema |
|---|---|---|
| `GET /api/hangar/aircraft/{registrationNumber}` | aircraft-service | `http/aircraft.schema.json` |
| `GET /api/routes/{routeId}` | route-service | `http/route.schema.json` |

As restantes chamadas HTTP do sistema não estão cobertas por estes contratos.

## gRPC

| Serviço | Servidor → cliente | Testes |
|---|---|---|
| `aircraft.proto` | aircraft-service → maintenance-service | `AircraftGrpcServerContractTest`, `AircraftGrpcAdapterTest`, `ProtoContractTest` |
| `route.proto` | route-service → aircraft-service | `RouteGrpcServerContractTest`, `RouteGrpcAdapterTest`, `ProtoContractTest` |

## Execução

```bash
./mvnw verify
```

O CI corre este comando em cada pull request para `main`, por isso uma violação de contrato impede o job de testes de passar.

## Alterar um contrato

1. Alterar o schema e os exemplos.
2. Adaptar produtor e consumidor no mesmo pull request.
3. Manter a compatibilidade durante um canary (ver a secção 7.6 de `deploy/docs/deployment.md`).

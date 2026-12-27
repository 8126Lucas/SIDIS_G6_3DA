# Architecture Decision Records

Index of the decisions of the project, with their authors ([issue #62](https://github.com/8126Lucas/SIDIS_G6_3DA/issues/62)). The files are in [`docs/architecture/decisions/`](../architecture/decisions/), where the rest of the documentation links to them.

| ADR | Decision | Author | Status | Issue |
| :--- | :--- | :--- | :--- | :--- |
| [003](../architecture/decisions/ADR-003-shared-postgres-event-store.md) | Event store in the shared PostgreSQL | Lucas Santos (1241008) | Accepted | #45 |
| [004](../architecture/decisions/ADR-004-event-sourcing-and-upcasting.md) | Event sourcing, replay and event versions for the aircraft | Lucas Santos (1241008) | Accepted | #46 |
| [005](../architecture/decisions/ADR-005-keycloak-replaces-auth-service.md) | Keycloak replaces `auth-service` | Martim Ferreira (1230850) | Accepted | #58 |
| [006](../architecture/decisions/ADR-006-user-token-vs-service-token.md) | User token or service token in each interaction | Martim Ferreira (1230850) | Accepted | #58 |
| [007](../architecture/decisions/ADR-007-sfo-orchestrated-saga.md) | Flight scheduling (SFO) as an orchestrated Saga | Gustavo Abrantes (1231121) | Implemented | #51, #53, #55, #65 |
| [008](../architecture/decisions/ADR-008-grpc-internal-communication.md) | gRPC between services | Lucas Santos (1241008) | Accepted | #48 |
| [009](../architecture/decisions/ADR-009-mtls-in-application-vs-service-mesh.md) | mTLS in the application instead of a service mesh | Martim Ferreira (1230850) | Accepted | #59 |
| [010](../architecture/decisions/ADR-010-kubernetes-secrets-vs-vault.md) | Kubernetes Secrets instead of Vault | Martim Ferreira (1230850) | Accepted | #59 |
| [011](../architecture/decisions/ADR-011-loki-jaeger-vs-elk-zipkin.md) | Jaeger and Loki instead of ELK and Zipkin | Martim Ferreira (1230850) | Accepted | #60 |
| [012](../architecture/decisions/ADR-012-gaum-choreographed-saga.md) | Unscheduled maintenance (GAUM) as a choreographed Saga | Gustavo Abrantes (1231121) | Proposed, design only | #66 |
| [013](../architecture/decisions/ADR-013-circuit-breakers.md) | Circuit breakers for calls between services | Gustavo Abrantes (1231121) | Implemented | #67 |
| [014](../architecture/decisions/ADR-014-rabbitmq-dead-letters.md) | Dead-letter queues in RabbitMQ | Gustavo Abrantes (1231121) | Implemented | #70 |
| [015](../architecture/decisions/ADR-015-retry-backoff-jitter.md) | Retries with exponential backoff and jitter | Gustavo Abrantes (1231121) | Implemented | #68 |
| [016](../architecture/decisions/ADR-016-timeout-bulkhead-fallback.md) | Timeouts, bulkheads and fallback | Gustavo Abrantes (1231121) | Implemented | #69 |
| [017](../architecture/decisions/ADR-017-rgpd-erasure-and-immutable-events.md) | RGPD: identity only in Keycloak, erasure by pseudonymization | Martim Ferreira (1230850) | Proposed | #62 |
| [018](../architecture/decisions/ADR-018-metrics-dashboards-and-alerts-as-code.md) | Metrics, dashboards and alerts as code | Martim Ferreira (1230850) | Accepted | #61 |

There is no ADR-001 or ADR-002 in the repository. ADR-018 had the number 015 until December 27, 2026, the same as the retry decision, so older commits call it ADR-015.

## Add an ADR

1. Copy [template.md](template.md) to `docs/architecture/decisions/ADR-<next number>-<short-title>.md`. The next number is **019**.
2. Whoever made the decision writes the ADR and signs it.
3. Add a line to the table above.
4. When a decision changes, do not rewrite the old ADR: write a new one and set the status of the old one to `Superseded by ADR-NNN`.

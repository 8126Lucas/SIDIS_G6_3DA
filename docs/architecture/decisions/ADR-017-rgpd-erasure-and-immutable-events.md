# ADR-017: Personal data (RGPD): identity only in Keycloak, erasure by pseudonymization

**Date:** December 27, 2026

**Status:** Proposed. The minimization and protection parts describe what is implemented. The erasure procedure was tested by hand (see Verification); it is not automated.

**Author:** Martim Ferreira (1230850)

**Domain:** Keycloak, all services, event store, observability (WP3, issue #62)

## Context
The system has an append-only event store (ADR-003, ADR-004) that records who made each change. The RGPD gives people the right to have their personal data erased (article 17) and asks for data minimization and limited storage (article 5), protection by design (article 25) and security (article 32). Deleting events would break the history: an aircraft is rebuilt from all its events, and their versions have no gaps.

The people concerned are the staff who use the system. There are no passenger or crew records. This is the personal data found in the code and in the databases:

| Where | Data | Why it is kept |
| :--- | :--- | :--- |
| Keycloak | Username, first and last name, email, password hash, roles | Identity and access |
| `aircraft_events.user_id` | Username (or `system`) | Who changed the aircraft |
| `sfo_saga.principal`, and the `principal` of Saga messages | Username | Who asked for the flight |
| `company_maintenance_records.technicians_username`, `.supervisor_id`, and their copy in Redis | Usernames | Who did and who approved the maintenance |
| `company_maintenance_records.description`, `.completion_notes` | Free text: may contain a name | Description of the work |
| `airport_contacts` | Phone and email of airports | Business contacts; personal only if they belong to a person |

A username is still personal data while Keycloak can link it to a person.

## Decision
1. **Identity stays in Keycloak.** The business services do not store names, email addresses, passwords or roles. Roles are read from the token in each request. The services store only the username, in the places of the table above.
2. **Events stay immutable, the reference to the person does not.** `user_id` is a column outside the event `payload`, and no code that rebuilds an aircraft reads it. The payload carries no user data, and new events must keep it that way.
3. **An erasure request is met in two parts:** delete the account in Keycloak, and replace the username with a random pseudonym in the business databases. The list of pseudonyms and people is not kept, so the change cannot be undone. The history still shows that the same (unknown) person made the changes.
4. **Records that the law requires** (for example maintenance approvals) can be exempt from erasure under article 17(3)(b). The person responsible for the data decides that before the procedure runs, and records the reason.
5. **Retention:**

| Data | Kept for | State |
| :--- | :--- | :--- |
| Logs (Loki) | 7 days | Implemented |
| Traces (Jaeger) | The last 5 000, in memory | Implemented |
| Metrics (Prometheus) | 2 days in Kubernetes; no user data | Implemented |
| Access token | 5 minutes | Implemented |
| Events, Sagas and maintenance records | Not defined yet | Pending: the group has to set a period per type |

6. **Protection:** mTLS for REST, gRPC and AMQP (ADR-009), roles from the JWT on each endpoint (ADR-005), secrets outside Git (ADR-010), and credentials masked in logs and traces (ADR-011).

### Erasure procedure

1. Check point 4 and record the request.
2. Delete the user in the Keycloak admin console, and in `keycloak/realm-aisafe.json` if it is a seed user: the realm is loaded again at each start. Tokens already issued stay valid for up to 5 minutes.
3. After those 5 minutes, choose one random pseudonym, for example `erased-<random UUID>`. Do not use a hash of the username, because it can be guessed. Run in the three databases:

   ```sql
   -- aircraft_db
   UPDATE aircraft_events SET user_id = :'pseudonym' WHERE user_id = :'username';
   -- flight_db
   UPDATE sfo_saga SET principal = :'pseudonym' WHERE principal = :'username';
   -- maintenance_db
   UPDATE company_maintenance_records SET supervisor_id = :'pseudonym' WHERE supervisor_id = :'username';
   UPDATE company_maintenance_records
      SET technicians_username = array_replace(technicians_username, :'username', :'pseudonym')
    WHERE :'username' = ANY (technicians_username);
   ```
4. Search `description` and `completion_notes` for the name and edit them by hand.
5. Restart `maintenance-service`: at startup it publishes every record again, which updates Redis.
6. Check the dead-letter queues for messages of that user, and delete them after they are handled. Logs and traces need nothing: they do not carry the username, and they expire.

## Alternatives considered
- **Crypto-shredding** (encrypt personal data with a key per person and delete the key): rejected for now. It fits personal data inside immutable payloads, and ours have none. It would add a key store and make reads depend on it. It becomes the right choice if an event ever has to carry personal data.
- **Delete the person's events:** rejected. The aircraft could no longer be rebuilt and the audit trail would have holes.
- **Delete only the Keycloak account:** not enough. Usernames are often made from the person's name, so they can identify someone even without Keycloak.
- **Store the Keycloak `sub` (a random id) instead of the username:** better for the future, because deleting the account would be almost enough. It changes `KeycloakJwtConverter` in the five services and the existing data, so it is left as an improvement.

## Consequences
- An erasure request can be met without touching the content or the order of the events.
- After an erasure, the audit trail no longer names the person. That is the purpose, but it cannot be undone.
- The procedure is manual, and one step (free text) depends on someone reading it.
- A new column or event with a username must be added to this procedure.
- Backups are not covered. There are none today; if they are created, they need an expiry date.
- Still open: PostgreSQL, Redis, Keycloak, Jaeger and Loki traffic is not encrypted ([security limits](../../security-mtls-and-secrets.md#8-known-limitations)), and data at rest is not encrypted by the system.

## Verification
Tested on the local cluster on December 27, 2026, with the initial data:

* `user_id` was replaced in all 44 events. `GET /api/v3/aircraft/{id}/state`, which rebuilds the aircraft from its events, gave exactly the same answer before and after for the 9 aircraft. The change was then reverted.
* The maintenance `UPDATE` replaced both columns in the 4 records, inside a transaction that was rolled back.
* Not tested: steps 2, 5 and 6, and the `sfo_saga` update.
* Masking of credentials in logs and traces: `SensitiveDataMaskingTest` ([RGPD section](../../observability-tracing-and-logs.md#4-rgpd)).

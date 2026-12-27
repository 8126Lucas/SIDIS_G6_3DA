# ADR: Event Sourcing, Read Model Replay, and Event Versioning (Upcasting) for Aircraft Aggregate

**Date:** December 1, 2026

**Status:** Accepted

**Author:** Lucas Santos (1241008)

**Domain:** `aircraft-service`

## 1. Context
In Sprint 2, `Aircraft` state was persisted as a mutable relational entity (`company_aircrafts`) alongside `AircraftModel` (`aircraft_models_catalog`), publishing state-sync events to RabbitMQ to update the Redis read model. For Sprint 3 (WP1), the `Aircraft` aggregate required full auditability of lifecycle transitions, flight/operational hours, component installations, and certifications, as well as the ability to reconstruct read models from the event stream and evolve event schemas safely over time without mutating historical records.

## 2. Decision
We refactored the `Aircraft` aggregate from CRUD persistence to pure **Event Sourcing**, while keeping `AircraftModel` as a traditional relational catalog entity:

1. **Append-Only Event Store (`EventStoreImpl`):** Replaced `AircraftCommandRepository` with `EventStoreImpl` backed by `AircraftEventJpaRepository` and the `aircraft_events` PostgreSQL table (`id`, `aggregate_id`, `version`, `schema_version`, `event_type`, `payload` as `jsonb`, `user_id`, `created_at`). Concurrency is enforced via `UNIQUE (aggregate_id, version)`, mapping `DataIntegrityViolationException` to `DomainException` (`409 Conflict`).
2. **Aggregate Rehydration (`Aircraft.rehydrate`):** Removed all JPA annotations from `Aircraft`. State mutations are exclusively derived by replaying ordered domain events (`AircraftRegistered`, `AircraftActivated`, `AircraftSentToMaintenance`, `AircraftRetired`, `AircraftSentInFlight`, `AircraftSpecsUpdated`, `AircraftOperationalHoursUpdated`, `AircraftFlightHoursUpdated`, `AircraftMeanRangeUpdated`, `AircraftComponentInstalled`, `AircraftComponentRemoved`, `AircraftCertificationAdded`, `AircraftFeatureAdded`).
3. **Read Model Projection & Replay (`AircraftRedisProjector`):** Asynchronous updates continue to flow via RabbitMQ (`aircraft.sync.queue`) into Redis (`AircraftRedis`). Additionally, `rebuildFromEventStore()` allows wiping Redis and deterministically reconstructing the entire read model by rehydrating all streams from `aircraft_events`.
4. **Schema Evolution (`schema_version` + `AircraftEventUpcaster`):** Every persisted event records an explicit `schema_version` (starting at `1`). Before applying an event in `Aircraft.apply()`, `AircraftEventUpcaster` transforms legacy `JsonNode` payloads in memory (e.g., supplying default `meanRange` and `status` values for v1 `AircraftRegistered` events) while keeping stored events immutable.

## 3. Consequences
### Positive:
- **Complete Audit Trail:** Every state change is immutably recorded with `user_id`, `created_at`, and sequential stream `version`.
- **Deterministic Read Model Recovery:** Redis caches can be rebuilt from scratch at any time via `rebuildFromEventStore()`.
- **Zero-Downtime Schema Compatibility:** Historical events in `aircraft_events` never need in-place data migrations when event structures evolve.

### Negative:
- **Rehydration Overhead:** Loading an aircraft on the write side requires fetching and deserializing its event stream (`O(N)` with stream length), mitigated by keeping read/analytics queries strictly on Redis.
- **Serialization Coupling:** Domain value objects embedded in event payloads (such as `AircraftModel`, `AircraftSpecs`, `InstalledComponent`, `AircraftCertification`, and `SeatingPack`) must remain Jackson-deserializable across versions.
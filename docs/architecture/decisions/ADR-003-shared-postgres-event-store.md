# ADR: Shared PostgreSQL use for Event Store

**Date:** November 29, 2026

**Status:** Accepted

**Author:** Lucas Santos (1241008)

**Domain:** `aircraft-service`

## 1. Context
Sprint 3 (WP1) required the implementation of the Event Sourcing pattern for the `Aircraft` aggregate. The Sprint's brief asks for a explicit refinement in the database-per-instance approach, requiring for the Event Store database to be shared by several replicas of the microsservice in the Kubernetes cluster to guarantee a central point of control of concurrency and consistency.

## 2. Decision
We've decided to use the pre-existing and shared PostgreSQL database (`aircraft_db`), which had been previously centralized in Sprint 2 to support the CQRS model. Event persistency will be done through an append-only table (`aircraft-events`) in this relational database.

## 3. Consequences
### Positive:
- **Atomicity and Native Optimist Lock:** While using a relational DB, we've applied the `UNIQUE (aggregate_id, version)` constraint. This delegates the distributed concurrency race conditions resolution to the PostgreSQL ACID engine, avoiding that two instances save the same airplane version at the same time.
- **Operational Simplicity:** We did not implement a new specialized technology in the stack (like a EventStoreDB or Kafka) just for storage, reducing maintenance complexity for the group.

### Negative:
- **Writing Scalability:** Long term (outside the academic sphere), to couple the append of heavy events in a relational database may generate bottlenecks in PostgreSQL master node in the face of a NoSQL solution exclusively created for streams.
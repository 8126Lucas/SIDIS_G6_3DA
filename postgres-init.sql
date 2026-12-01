CREATE DATABASE aircraft_db;
CREATE DATABASE maintenance_db;
CREATE DATABASE airport_db;
CREATE DATABASE flight_db;
CREATE DATABASE route_db;

\connect aircraft_db

CREATE TABLE aircraft_events (
    id UUID PRIMARY KEY,
    aggregate_id VARCHAR(255) NOT NULL,
    version INT NOT NULL,
    schema_version INT NOT NULL,
    event_type VARCHAR(255) NOT NULL,
    payload JSONB NOT NULL,
    user_id VARCHAR(255) NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_aircraft_events_aggregate_version UNIQUE (aggregate_id, version)
);
CREATE INDEX idx_aircraft_events_aggregate_id ON aircraft_events(aggregate_id);
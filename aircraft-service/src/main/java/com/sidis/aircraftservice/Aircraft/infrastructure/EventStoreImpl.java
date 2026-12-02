package com.sidis.aircraftservice.Aircraft.infrastructure;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sidis.aircraftservice.Aircraft.domain.Aircraft;
import com.sidis.aircraftservice.Aircraft.domain.AircraftEvent;
import com.sidis.aircraftservice.Aircraft.domain.AircraftSnapshot;
import com.sidis.aircraftservice.exceptions.DomainException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Component
public class EventStoreImpl {
    private final AircraftEventJpaRepository eventRepository;
    private final AircraftSnapshotJpaRepository snapshotRepository;
    private final ObjectMapper objectMapper;

    public EventStoreImpl(AircraftEventJpaRepository eventRepository,
                          AircraftSnapshotJpaRepository snapshotRepository,
                          ObjectMapper objectMapper) {
        this.eventRepository = eventRepository;
        this.snapshotRepository = snapshotRepository;
        this.objectMapper = objectMapper;
    }

    public void append(String aggregateId, int expectedVersion, String eventType, String payloadJson) {
        String currentUser = "system";
        if (SecurityContextHolder.getContext().getAuthentication() != null) {
            currentUser = SecurityContextHolder.getContext().getAuthentication().getName();
        }

        AircraftEvent aircraftEvent = new AircraftEvent();
        aircraftEvent.setAggregateId(aggregateId);
        aircraftEvent.setVersion(expectedVersion);
        aircraftEvent.setSchemaVersion(1);
        aircraftEvent.setEventType(eventType);
        aircraftEvent.setPayload(payloadJson);
        aircraftEvent.setUserId(currentUser);

        try {
            eventRepository.saveAndFlush(aircraftEvent);
            if (expectedVersion % 11 == 0) {
                saveSnapshot(aggregateId, expectedVersion);
            }
        } catch (DataIntegrityViolationException e) {
            throw new DomainException("Optimal concurrency: Version " + expectedVersion +
                    " has already been modified for aircraft " + aggregateId);
        }
    }

    private void saveSnapshot(String aggregateId, int currentVersion) {
        Aircraft aircraft = load(aggregateId);

        try {
            String snapshotPayload = objectMapper.writeValueAsString(aircraft);
            AircraftSnapshot snapshot = new AircraftSnapshot();
            snapshot.setAggregateId(aggregateId);
            snapshot.setVersion(currentVersion);
            snapshot.setPayload(snapshotPayload);
            snapshotRepository.save(snapshot);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to serialize aircraft snapshot for " + aggregateId, e);
        }
    }

    public Aircraft load(String aggregateId) {
        var lastSnapshot = snapshotRepository.findTopByAggregateIdOrderByVersionDesc(aggregateId);

        if (lastSnapshot.isPresent()) {
            AircraftSnapshot snapshot = lastSnapshot.get();
            List<AircraftEvent> posteriorEvents = eventRepository.findByAggregateIdAndVersionGreaterThanOrderByVersionAsc(aggregateId, snapshot.getVersion());
            return Aircraft.rehydrate(snapshot, posteriorEvents);
        } else {
            List<AircraftEvent> stream = eventRepository.findByAggregateIdOrderByVersionAsc(aggregateId);
            if (stream.isEmpty()) {
                throw new IllegalArgumentException("Aircraft stream is empty for " + aggregateId);
            }
            return Aircraft.rehydrate(stream);
        }
    }

    public Aircraft loadAt(String aggregateId, LocalDateTime at) {
        Optional<AircraftSnapshot> snapshotOptional = snapshotRepository.findTopByAggregateIdAndCreatedAtLessThanEqualOrderByVersionDesc(aggregateId, at);

        if (snapshotOptional.isPresent()) {
            AircraftSnapshot snapshot = snapshotOptional.get();
            List<AircraftEvent> posteriorEvents = eventRepository.findByAggregateIdAndVersionGreaterThanAndCreatedAtLessThanEqualOrderByVersionAsc(aggregateId, snapshot.getVersion(), at);
            return Aircraft.rehydrate(snapshot, posteriorEvents);
        } else {
            List<AircraftEvent> stream = eventRepository.findByAggregateIdAndCreatedAtLessThanEqualOrderByVersionAsc(aggregateId, at);
            if (stream.isEmpty()) {
                throw new IllegalArgumentException("No aircraft history found for " + aggregateId + " at " + at);
            }
            return Aircraft.rehydrate(stream);
        }
    }
}

package com.sidis.aircraftservice.Aircraft.infrastructure;

import com.sidis.aircraftservice.Aircraft.domain.AircraftEvent;
import com.sidis.aircraftservice.exceptions.DomainException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

@Component
public class EventStoreImpl {
    private final AircraftEventJpaRepository repository;

    public EventStoreImpl(AircraftEventJpaRepository repository) {
        this.repository = repository;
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
            repository.saveAndFlush(aircraftEvent);
        } catch (DataIntegrityViolationException e) {
            throw new DomainException("Optimal concurrency: Version " + expectedVersion +
                    " has already been modified for aircraft " + aggregateId);
        }
    }
}

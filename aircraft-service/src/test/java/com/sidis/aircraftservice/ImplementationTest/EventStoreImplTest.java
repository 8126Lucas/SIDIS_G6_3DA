package com.sidis.aircraftservice.ImplementationTest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sidis.aircraftservice.Aircraft.domain.AircraftEvent;
import com.sidis.aircraftservice.Aircraft.domain.AircraftSnapshot;
import com.sidis.aircraftservice.Aircraft.infrastructure.AircraftEventJpaRepository;
import com.sidis.aircraftservice.Aircraft.infrastructure.AircraftSnapshotJpaRepository;
import com.sidis.aircraftservice.Aircraft.infrastructure.EventStoreImpl;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class EventStoreImplTest {
    @Autowired
    private AircraftEventJpaRepository eventRepository;
    @Autowired
    private AircraftSnapshotJpaRepository snapshotRepository;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private EntityManager entityManager;
    private EventStoreImpl eventStore;

    @BeforeEach
    void setUp() {
        eventStore = new EventStoreImpl(eventRepository, snapshotRepository, objectMapper);
    }

    @Test
    void shouldAppendAndRetrieveEventStream() {
        String registration = "LS-TST";
        String payloadV1 = "{\"model\": \"A320\", \"status\": \"INACTIVE\"}";
        String payloadV2 = "{\"status\": \"AVAILABLE\"}";

        eventStore.append(registration, 1, "AircraftRegistered", payloadV1);
        eventStore.append(registration, 2, "AircraftActivated", payloadV2);

        entityManager.flush();
        entityManager.clear();

        List<AircraftEvent> stream = eventRepository.findByAggregateIdOrderByVersionAsc(registration);

        assertNotNull(stream);
        assertEquals(2, stream.size());

        AircraftEvent event1 = stream.get(0);
        assertEquals(registration, event1.getAggregateId());
        assertEquals(1, event1.getVersion());
        assertEquals("AircraftRegistered", event1.getEventType());
        assertEquals(payloadV1, event1.getPayload());

        AircraftEvent event2 = stream.get(1);
        assertEquals(registration, event2.getAggregateId());
        assertEquals(2, event2.getVersion());
        assertEquals("AircraftActivated", event2.getEventType());
        assertEquals(payloadV2, event2.getPayload());
    }

    @Test
    void shouldReturnEmptyStreamWhenAircraftDoesNotExist() {
        List<AircraftEvent> stream = eventRepository.findByAggregateIdOrderByVersionAsc("UNKNOWN");
        assertTrue(stream.isEmpty());
    }

    @Test
    void shouldCreateSnapshotAtVersion11() {
        String registration = "LS-SNAP";
        String payload = "{\"status\": \"AVAILABLE\"}";

        for (int i = 1; i <= 11; i++) {
            eventStore.append(registration, i, "AircraftActivated", payload);
        }

        entityManager.flush();
        entityManager.clear();

        List<AircraftEvent> events = eventRepository.findByAggregateIdOrderByVersionAsc(registration);
        assertEquals(11, events.size());

        Optional<AircraftSnapshot> snapshotOptional = snapshotRepository.findTopByAggregateIdOrderByVersionDesc(registration);
        assertTrue(snapshotOptional.isPresent());
        assertEquals(11, snapshotOptional.get().getVersion());

        System.out.println("Snapshot Payload: " + snapshotOptional.get().getPayload());
    }
}
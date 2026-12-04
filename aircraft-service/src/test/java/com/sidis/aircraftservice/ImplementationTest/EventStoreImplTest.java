package com.sidis.aircraftservice.ImplementationTest;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sidis.aircraftservice.Aircraft.domain.Aircraft;
import com.sidis.aircraftservice.Aircraft.domain.AircraftAvailability;
import com.sidis.aircraftservice.Aircraft.domain.AircraftEvent;
import com.sidis.aircraftservice.Aircraft.domain.AircraftSnapshot;
import com.sidis.aircraftservice.Aircraft.infrastructure.AircraftEventJpaRepository;
import com.sidis.aircraftservice.Aircraft.infrastructure.AircraftSnapshotJpaRepository;
import com.sidis.aircraftservice.Aircraft.infrastructure.EventStoreImpl;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@Import(JacksonAutoConfiguration.class)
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

    @Test
    void shouldLoadUsingSnapshotAndSubsequentEvents() {
        String reg = "CS-FFW";
        eventStore.append(reg, 1, "AircraftRegistered", """
                {
                  "model": {"modelName": "A320neo", "manufacturer": "Airbus"},
                  "manufacturingDate": "2021-06-15",
                  "totalOperationalHours": 100.0,
                  "totalFlightHours": 80.0,
                  "meanRange": 0.0,
                  "status": "INACTIVE"
                }
                """);

        for (int v = 2; v <= 13; v++) {
            eventStore.append(reg, v, "AircraftFlightHoursUpdated", "{\"additionalHours\": 10.0}");
        }
        entityManager.flush();
        entityManager.clear();

        Optional<AircraftSnapshot> snapshot = snapshotRepository.findTopByAggregateIdOrderByVersionDesc(reg);
        assertTrue(snapshot.isPresent());
        assertEquals(11, snapshot.get().getVersion());

        Aircraft loaded = eventStore.load(reg);
        assertEquals(13, loaded.getVersion());
        assertEquals(200.0, loaded.getTotalFlightHours());
    }

    @Test
    void shouldReconstructTemporalStateBeforeAndAfterSnapshot() throws InterruptedException {
        String reg = "CS-TMP";
        LocalDateTime beforeCreation = LocalDateTime.now().minusSeconds(5);

        // v1
        eventStore.append(reg, 1, "AircraftRegistered", """
                {
                  "model": {"modelName": "737-800", "manufacturer": "Boeing"},
                  "manufacturingDate": "2020-01-01",
                  "totalOperationalHours": 50.0,
                  "totalFlightHours": 40.0,
                  "meanRange": 0.0,
                  "status": "INACTIVE"
                }
                """);
        entityManager.flush();
        Thread.sleep(20);
        LocalDateTime atV1 = LocalDateTime.now();
        Thread.sleep(20);

        // v2..v11
        eventStore.append(reg, 2, "AircraftActivated", "{}");
        for (int v = 3; v <= 11; v++) {
            eventStore.append(reg, v, "AircraftFlightHoursUpdated", "{\"additionalHours\": 5.0}");
        }
        entityManager.flush();
        Thread.sleep(20);
        LocalDateTime atSnapshotV11 = LocalDateTime.now();
        Thread.sleep(20);

        // v12
        eventStore.append(reg, 12, "AircraftSentToMaintenance", "{}");
        entityManager.flush();
        LocalDateTime atV12 = LocalDateTime.now();

        assertThrows(RuntimeException.class, () -> eventStore.loadAt(reg, beforeCreation));

        Aircraft stateAtV1 = eventStore.loadAt(reg, atV1);
        assertEquals(1, stateAtV1.getVersion());
        assertEquals(AircraftAvailability.INACTIVE, stateAtV1.getStatus());
        assertEquals(40.0, stateAtV1.getTotalFlightHours());

        Aircraft stateAtV11 = eventStore.loadAt(reg, atSnapshotV11);
        assertEquals(11, stateAtV11.getVersion());
        assertEquals(AircraftAvailability.AVAILABLE, stateAtV11.getStatus());
        assertEquals(85.0, stateAtV11.getTotalFlightHours());

        Aircraft stateAtV12 = eventStore.loadAt(reg, atV12);
        assertEquals(12, stateAtV12.getVersion());
        assertEquals(AircraftAvailability.MAINTENANCE, stateAtV12.getStatus());
    }
}
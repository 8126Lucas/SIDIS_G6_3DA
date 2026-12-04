package com.sidis.aircraftservice.ImplementationTest;

import com.sidis.aircraftservice.Aircraft.infrastructure.EventStoreImpl;
import com.sidis.aircraftservice.exceptions.DomainException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import jakarta.persistence.EntityManager;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({EventStoreImpl.class, JacksonAutoConfiguration.class})
public class AircraftEventTest {
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private EventStoreImpl eventStore;

    @Test
    public void shouldFailByVersionConflict() {
        String aggregateId = "PT-ABC";
        int version = 1;
        String eventType = "AircraftRegistered";
        String payload = "{\"model\": \"Boeing 737\"}";

        assertDoesNotThrow(() -> eventStore.append(aggregateId, version, eventType, payload));

        DomainException exception = assertThrows(DomainException.class, () -> {
            eventStore.append(aggregateId, version, "AircraftReserved", "{}");
            entityManager.flush();
        });

        assertEquals("Optimal concurrency: Version 1 has already been modified for aircraft PT-ABC", exception.getMessage());
    }
}

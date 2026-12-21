package com.sidis.aircraftservice.Saga;

import com.sidis.aircraftservice.Aircraft.domain.AircraftEvent;
import com.sidis.aircraftservice.Aircraft.infrastructure.EventStoreImpl;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static com.sidis.aircraftservice.Saga.SagaMessage.Type.*;
import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest(showSql = false)
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({SfoAircraftListener.class, EventStoreImpl.class, JacksonAutoConfiguration.class})
class SfoAircraftPersistenceTest {
    @TestConfiguration
    static class Config {
        @Bean
        Jackson2JsonMessageConverter messageConverter() {
            return new Jackson2JsonMessageConverter();
        }
    }

    @Autowired EntityManager entityManager;
    @Autowired SfoAircraftListener listener;
    @Autowired EventStoreImpl events;

    private final String registration = "CS-" + UUID.randomUUID();

    @BeforeEach
    void registerAircraft() {
        events.append(registration, 1, "AircraftRegistered", "{}");
        events.append(registration, 2, "AircraftActivated", "{}");
        entityManager.clear();
    }

    @Test
    void locksFirstEventAndReplaysPersistedDecisionOnConflict() {
        var command = reserve("10:00", "11:00");
        listener.onCommand(command);
        var stream = entityManager.createQuery("""
                select e from AircraftEvent e where e.aggregateId = :registration order by e.version
                """, AircraftEvent.class).setParameter("registration", registration).getResultList();
        assertEquals(LockModeType.PESSIMISTIC_WRITE, entityManager.getLockMode(stream.getFirst()));
        assertNotEquals(LockModeType.PESSIMISTIC_WRITE, entityManager.getLockMode(stream.getLast()));
        var original = storedReply(command);
        assertEquals(AIRCRAFT_RESERVED, original.type());

        listener.onCommand(command);
        assertEquals(original, storedReply(command));
        assertNotNull(entityManager.find(AircraftBooking.class, command.sagaId()));
    }

    @Test
    void requiresAtLeast36MinutesOnEitherSideOfBooking() {
        checkWindow("10:00", "11:00", AIRCRAFT_RESERVED);
        checkWindow("11:35", "12:30", AIRCRAFT_REJECTED);
        checkWindow("11:36", "12:30", AIRCRAFT_RESERVED);
        checkWindow("08:00", "09:25", AIRCRAFT_REJECTED);
        checkWindow("08:00", "09:24", AIRCRAFT_RESERVED);
    }

    private void checkWindow(String start, String end, SagaMessage.Type expected) {
        var command = reserve(start, end);
        listener.onCommand(command);
        var reply = storedReply(command);
        assertEquals(expected, reply.type());
        if (expected == AIRCRAFT_REJECTED) {
            assertEquals("TURNAROUND", reply.payloadString("reason"));
            assertNull(entityManager.find(AircraftBooking.class, command.sagaId()));
        } else {
            assertNotNull(entityManager.find(AircraftBooking.class, command.sagaId()));
        }
    }

    private SagaMessage storedReply(SagaMessage command) {
        entityManager.flush();
        entityManager.clear();
        var receipt = entityManager.find(SfoAircraftReceipt.class, command.sagaId());
        return receipt.process(command, () -> fail("Missing persisted reply"));
    }

    private SagaMessage reserve(String start, String end) {
        return new SagaMessage(UUID.randomUUID(), UUID.randomUUID(), 1L, RESERVE_AIRCRAFT, 1,
                "planner", Instant.now(), Map.of("registrationNumber", registration,
                "windowStart", "2027-01-02T" + start, "windowEnd", "2027-01-02T" + end));
    }
}

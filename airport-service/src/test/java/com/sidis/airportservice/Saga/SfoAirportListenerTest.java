package com.sidis.airportservice.Saga;

import com.sidis.airportservice.Airport.domain.Airport;
import com.sidis.airportservice.Airport.domain.AirportLocation;
import com.sidis.airportservice.Airport.domain.AirportStatus;
import com.sidis.airportservice.Airport.domain.Certification;
import com.sidis.airportservice.Airport.domain.Facilities;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.sidis.airportservice.Saga.SagaMessage.Type.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = {
        "spring.config.name=sfo-test",
        "spring.datasource.url=jdbc:h2:mem:airport;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(SfoAirportListener.class)
class SfoAirportListenerTest {
    @MockitoBean RabbitTemplate rabbit;
    @Autowired SfoAirportListener listener;
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate transactions;

    @Test
    void rejectsMalformedCommandsWithoutRequeue() {
        assertThrows(AmqpRejectAndDontRequeueException.class, () -> listener.onCommand(null));
        assertInvalid(null);
        assertInvalid(Map.of());
        assertInvalid(Map.of("originIata", " ", "scheduledDeparture", "2027-01-02T10:00"));
        assertInvalid(Map.of("originIata", "OPO"));
        assertInvalid(Map.of("originIata", "OPO", "scheduledDeparture", "2027-02-30T12:00"));
        verifyNoInteractions(rabbit);
    }

    private void assertInvalid(Map<String, Object> payload) {
        var command = new SagaMessage(UUID.randomUUID(), UUID.randomUUID(), 1L, RESERVE_SLOT, 1,
                "planner", Instant.now(), payload);
        assertThrows(AmqpRejectAndDontRequeueException.class, () -> listener.onCommand(command));
        assertNull(MDC.get("sagaId"));
    }

    @Test
    void readsFlightEnvelopeWithRemoteJavaTypeHeader() {
        var converter = new Jackson2JsonMessageConverter();
        var command = reserve(UUID.randomUUID());
        var message = converter.toMessage(command, new MessageProperties());
        var properties = message.getMessageProperties();
        properties.setHeader("__TypeId__", "com.sidis.flightservice.Saga.domain.SagaMessage");
        properties.setInferredArgumentType(SagaMessage.class);
        assertEquals(command, converter.fromMessage(message));
    }

    @Test
    void duplicateReserveAndReleaseOnlyAffectTheOwningSaga() {
        var certificate = new Certification("ICAO", "SAFETY", LocalDate.of(2026, 1, 1), LocalDate.of(2028, 1, 1));
        var airport = new Airport("OPO", "Civil", "Porto", AirportStatus.OPERATIONAL,
                new AirportLocation("Porto", -8.68, 41.24, "Porto", "Europe/Lisbon", "Portugal"),
                new Facilities(1, List.of(), 35), 313.0, null, List.of(certificate), null, null);
        transactions.executeWithoutResult(status -> entityManager.persist(airport));

        UUID owner = UUID.randomUUID();
        SagaMessage reserve = reserve(owner);
        listener.onCommand(reserve);
        listener.onCommand(reserve);
        listener.onCommand(reserve(owner));
        assertNotNull(entityManager.find(DepartureSlot.class, owner));

        UUID other = UUID.randomUUID();
        listener.onCommand(reserve(other));
        assertNull(entityManager.find(DepartureSlot.class, other));
        listener.onCommand(release(other));
        assertNotNull(entityManager.find(DepartureSlot.class, owner));

        listener.onCommand(release(owner));
        listener.onCommand(release(owner));
        listener.onCommand(reserve);
        assertNull(entityManager.find(DepartureSlot.class, owner));
        UUID next = UUID.randomUUID();
        listener.onCommand(reserve(next));
        assertNotNull(entityManager.find(DepartureSlot.class, next));
    }

    @ParameterizedTest
    @CsvSource({
            "07:00-22:00,06:59,false", "07:00-22:00,07:00,true",
            "07:00-22:00,21:59,true", "07:00-22:00,22:00,false",
            "06:00-23:00,22:59,true", "06:00-23:00,23:00,false",
            "06:00-23:00,00:00,false", "06:00-23:00,05:59,false", "06:00-23:00,06:00,true",
            "20:00-06:00,00:01,true", "20:00-06:00,06:00,false",
            "24h,03:00,true", "00:00-24:00,23:59,true", "invalid,10:00,false"
    })
    void checksLocalDepartureHours(String hours, String time, boolean allowed) {
        assertEquals(allowed, SfoDepartureHours.allows(hours, LocalTime.parse(time)));
    }

    @Test
    void departureAtTheSameLocalTimeDependsOnTheOriginHours() {
        var restricted = airportWithHours("FAO", "06:00-23:00");
        var unrestricted = airportWithHours("FNC", "24h");
        transactions.executeWithoutResult(status -> {
            entityManager.persist(restricted);
            entityManager.persist(unrestricted);
        });

        var night = "2027-01-02T23:00";
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        listener.onCommand(new SagaMessage(UUID.randomUUID(), first, 1L, RESERVE_SLOT, 1, "planner",
                Instant.now(), Map.of("originIata", "FAO", "scheduledDeparture", night)));
        listener.onCommand(new SagaMessage(UUID.randomUUID(), second, 2L, RESERVE_SLOT, 1, "planner",
                Instant.now(), Map.of("originIata", "FNC", "scheduledDeparture", night)));

        assertNull(entityManager.find(DepartureSlot.class, first));
        assertNotNull(entityManager.find(DepartureSlot.class, second));
        verify(rabbit).convertAndSend(eq("sfo.replies"), eq("reply.airport.slot-rejected"),
                argThat((SagaMessage r) -> first.equals(r.sagaId()) && "CURFEW".equals(r.payloadString("reason"))),
                any(MessagePostProcessor.class));
    }

    private Airport airportWithHours(String iata, String hours) {
        var certificate = new Certification("ICAO", "SAFETY", LocalDate.of(2026, 1, 1), LocalDate.of(2028, 1, 1));
        var airport = new Airport(iata, "Civil", iata, AirportStatus.OPERATIONAL,
                new AirportLocation(iata, -8.0, 38.0, iata, "Europe/Lisbon", "Portugal"),
                new Facilities(1, List.of(), 20), 313.0, null, List.of(certificate), null, null);
        airport.changeOperationalHours(hours);
        return airport;
    }

    @Test
    void curfewIsRejectedBeforeBookingAndReplayedOnRetry() {
        var airport = new Airport("LIS", "Civil", "Lisboa", AirportStatus.OPERATIONAL,
                new AirportLocation("Lisboa", -9.13, 38.77, "Lisboa", "Europe/Lisbon", "Portugal"),
                new Facilities(1, List.of(), 20), 313.0, null, null, null, null);
        transactions.executeWithoutResult(status -> entityManager.persist(airport));
        UUID sagaId = UUID.randomUUID();
        for (int attempt = 0; attempt < 2; attempt++) {
            listener.onCommand(new SagaMessage(UUID.randomUUID(), sagaId, 1L, RESERVE_SLOT, 1, "planner",
                    Instant.now(), Map.of("originIata", "LIS", "scheduledDeparture", "2027-01-02T22:00")));
        }

        var replies = ArgumentCaptor.forClass(SagaMessage.class);
        verify(rabbit, times(2)).convertAndSend(eq("sfo.replies"), eq("reply.airport.slot-rejected"),
                replies.capture(), any(MessagePostProcessor.class));
        assertEquals("CURFEW", replies.getValue().payloadString("reason"));
        assertEquals(1, replies.getAllValues().stream().distinct().count());
        assertNull(entityManager.find(DepartureSlot.class, sagaId));
    }

    @Test
    void releaseBeforeReservePreventsLateBooking() {
        UUID sagaId = UUID.randomUUID();
        listener.onCommand(release(sagaId));
        listener.onCommand(reserve(sagaId));
        var reply = ArgumentCaptor.forClass(SagaMessage.class);
        verify(rabbit).convertAndSend(eq("sfo.replies"), eq("reply.airport.slot-rejected"),
                reply.capture(), any(MessagePostProcessor.class));
        assertEquals("SLOT_ALREADY_RELEASED", reply.getValue().payloadString("reason"));
        assertNull(entityManager.find(DepartureSlot.class, sagaId));
    }

    private SagaMessage reserve(UUID sagaId) {
        return new SagaMessage(UUID.randomUUID(), sagaId, 1L, RESERVE_SLOT, 1, "planner", Instant.now(),
                Map.of("originIata", "OPO", "scheduledDeparture", "2027-01-02T10:00"));
    }

    private SagaMessage release(UUID sagaId) {
        return new SagaMessage(UUID.randomUUID(), sagaId, 1L, RELEASE_SLOT, 1, "planner", Instant.now(), Map.of());
    }
}

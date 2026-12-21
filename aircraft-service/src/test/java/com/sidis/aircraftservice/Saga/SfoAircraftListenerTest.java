package com.sidis.aircraftservice.Saga;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static com.sidis.aircraftservice.Saga.SagaMessage.Type.*;
import static org.junit.jupiter.api.Assertions.*;

class SfoAircraftListenerTest {
    private final UUID sagaId = UUID.randomUUID();

    @Test
    void redeliveryAndNewAttemptReuseTheOriginalBooking() {
        var receipt = receipt();
        var command = reserve(1L);
        var original = receipt.process(command, () -> command.reply(AIRCRAFT_RESERVED));

        assertEquals(AIRCRAFT_RESERVED, original.type());
        assertEquals(original, receipt.process(command, () -> fail("duplicate booking")));
        assertEquals(original, receipt.process(reserve(1L), () -> fail("retry repeated booking")));
    }

    @Test
    void retryKeepsOriginalRejection() {
        var receipt = receipt();
        var command = reserve(1L);
        var original = receipt.process(command, () -> command.reject(AIRCRAFT_REJECTED, "TURNAROUND"));

        var replay = receipt.process(reserve(1L), () -> fail("second availability check"));
        assertEquals(original.messageId(), replay.messageId());
        assertEquals("TURNAROUND", replay.payloadString("reason"));
    }

    @Test
    void sameSagaCannotReserveForAnotherFlight() {
        var receipt = receipt();
        assertThrows(AmqpRejectAndDontRequeueException.class,
                () -> receipt.process(reserve(2L), () -> fail("different flight")));
    }

    private SfoAircraftReceipt receipt() {
        var receipt = new SfoAircraftReceipt();
        ReflectionTestUtils.setField(receipt, "sagaId", sagaId);
        ReflectionTestUtils.setField(receipt, "flightId", 1L);
        return receipt;
    }

    private SagaMessage reserve(Long flightId) {
        return new SagaMessage(UUID.randomUUID(), sagaId, flightId, RESERVE_AIRCRAFT, 1, "planner",
                Instant.now(), Map.of("registrationNumber", "CS-TQA",
                "windowStart", "2027-01-02T10:00", "windowEnd", "2027-01-02T11:00"));
    }
}

package com.sidis.airportservice.Saga;

import org.springframework.amqp.AmqpRejectAndDontRequeueException;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.UUID;

/** Local view of the SFO v1 envelope. */
public record SagaMessage(UUID messageId, UUID sagaId, Long flightId, Type type, int schemaVersion,
                          String principal, Instant occurredAt, Map<String, Object> payload) {

    public static final String X_PRINCIPAL = "x-principal";

    public enum Type {
        RESERVE_SLOT(null),
        RELEASE_SLOT(null),
        SLOT_RESERVED("reply.airport.slot-reserved"),
        SLOT_REJECTED("reply.airport.slot-rejected"),
        SLOT_RELEASED("reply.airport.slot-released");

        final String replyKey;

        Type(String replyKey) {
            this.replyKey = replyKey;
        }
    }

    String payloadString(String key) {
        if (payload == null || !(payload.get(key) instanceof String value) || value.isBlank()) {
            throw new AmqpRejectAndDontRequeueException("Missing or invalid SFO field " + key);
        }
        return value;
    }

    LocalDateTime payloadTime(String key) {
        try {
            return LocalDateTime.parse(payloadString(key));
        } catch (DateTimeParseException ex) {
            throw new AmqpRejectAndDontRequeueException("Invalid SFO timestamp " + key, ex);
        }
    }

    SagaMessage reply(Type result) {
        return response(result, Map.of());
    }

    SagaMessage reject(Type result, String reason) {
        return response(result, Map.of("reason", reason));
    }

    private SagaMessage response(Type result, Map<String, Object> data) {
        return new SagaMessage(UUID.randomUUID(), sagaId, flightId, result, 1, principal, Instant.now(), data);
    }
}

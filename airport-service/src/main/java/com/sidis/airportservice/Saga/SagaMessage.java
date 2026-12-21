package com.sidis.airportservice.Saga;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/** Local view of the SFO v1 envelope. */
public record SagaMessage(UUID messageId, UUID sagaId, Long flightId, Type type, int schemaVersion,
                          String principal, Instant occurredAt, Map<String, Object> payload) {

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
        return payload.get(key).toString();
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

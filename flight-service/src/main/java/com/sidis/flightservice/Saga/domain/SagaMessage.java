package com.sidis.flightservice.Saga.domain;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Envelope shared by every SFO command and reply.
 * <ul>
 *   <li>{@code messageId}: unique per message, used for de-duplication (#55);</li>
 *   <li>{@code sagaId}: correlation id; participants also use it as the reservation key,
 *       so commands are idempotent and a compensation can be sent even if the original reply was lost;</li>
 *   <li>{@code principal}: user that started the Saga (from the JWT), for the audit trail;</li>
 *   <li>{@code schemaVersion}: allows the payload to evolve.</li>
 * </ul>
 * A single envelope (instead of one Java class per message) keeps the contract independent of
 * Java class names, which matters because each service deserialises it with its own classes.
 */
public record SagaMessage(
        UUID messageId,
        UUID sagaId,
        Long flightId,
        SagaMessageType type,
        int schemaVersion,
        String principal,
        Instant occurredAt,
        Map<String, Object> payload
) {
    public static final int CURRENT_SCHEMA_VERSION = 1;

    public static SagaMessage of(UUID sagaId, Long flightId, SagaMessageType type,
                                 String principal, Map<String, Object> payload) {
        return new SagaMessage(UUID.randomUUID(), sagaId, flightId, type,
                CURRENT_SCHEMA_VERSION, principal, Instant.now(), payload);
    }

    public String payloadString(String key) {
        Object value = payload == null ? null : payload.get(key);
        return value == null ? null : value.toString();
    }
}

package com.sidis.airportservice.Saga;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;

import java.util.UUID;
import java.util.function.Supplier;

@Entity
@Table(name = "sfo_airport_receipts")
public class SfoAirportReceipt {
    @Id
    @Column(name = "saga_id")
    private UUID sagaId;

    @Column(name = "flight_id", nullable = false)
    private Long flightId;

    private UUID commandId;

    @JdbcTypeCode(SqlTypes.JSON)
    private SagaMessage reply;

    private UUID releaseId;

    @JdbcTypeCode(SqlTypes.JSON)
    private SagaMessage releaseReply;

    protected SfoAirportReceipt() {
    }

    SagaMessage process(SagaMessage command, Supplier<SagaMessage> operation) {
        if (!flightId.equals(command.flightId())) {
            throw new AmqpRejectAndDontRequeueException("Flight mismatch for Saga " + sagaId);
        }
        boolean release = command.type() == SagaMessage.Type.RELEASE_SLOT;
        if (command.messageId().equals(release ? commandId : releaseId)) {
            throw new AmqpRejectAndDontRequeueException("Message id reused for a different operation");
        }
        if (release) {
            if (releaseReply == null) {
                releaseId = command.messageId();
                releaseReply = operation.get();
            }
            return releaseReply;
        }
        if (reply == null) {
            commandId = command.messageId();
            reply = releaseReply == null ? operation.get()
                    : command.reject(SagaMessage.Type.SLOT_REJECTED, "SLOT_ALREADY_RELEASED");
        }
        return reply;
    }
}

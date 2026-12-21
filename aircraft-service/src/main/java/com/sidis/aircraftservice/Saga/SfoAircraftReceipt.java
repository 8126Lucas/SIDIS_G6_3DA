package com.sidis.aircraftservice.Saga;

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
@Table(name = "sfo_aircraft_receipts")
public class SfoAircraftReceipt {
    @Id
    @Column(name = "saga_id")
    private UUID sagaId;

    @Column(name = "flight_id", nullable = false)
    private Long flightId;

    private UUID commandId;

    @JdbcTypeCode(SqlTypes.JSON)
    private SagaMessage reply;

    protected SfoAircraftReceipt() {
    }

    SagaMessage process(SagaMessage command, Supplier<SagaMessage> operation) {
        if (!flightId.equals(command.flightId())) {
            throw new AmqpRejectAndDontRequeueException("Flight mismatch for Saga " + sagaId);
        }
        if (reply == null) {
            commandId = command.messageId();
            reply = operation.get();
        }
        return reply;
    }
}

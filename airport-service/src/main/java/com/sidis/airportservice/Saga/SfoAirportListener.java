package com.sidis.airportservice.Saga;

import com.sidis.airportservice.Airport.domain.Airport;
import com.sidis.airportservice.Airport.domain.AirportStatus;
import com.sidis.airportservice.infrastructure.messaging.RabbitMQConfig;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.rabbit.annotation.Argument;
import org.springframework.amqp.rabbit.annotation.Exchange;
import org.springframework.amqp.rabbit.annotation.Queue;
import org.springframework.amqp.rabbit.annotation.QueueBinding;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.function.Supplier;

import static com.sidis.airportservice.Saga.SagaMessage.Type.*;

@Component
public class SfoAirportListener {
    private static final Logger log = LoggerFactory.getLogger(SfoAirportListener.class);

    private final EntityManager entityManager;
    private final TransactionTemplate transactions;
    private final RabbitTemplate rabbit;

    public SfoAirportListener(EntityManager entityManager, TransactionTemplate transactions,
                             RabbitTemplate rabbit) {
        this.entityManager = entityManager;
        this.transactions = transactions;
        this.rabbit = rabbit;
    }

    @RabbitListener(bindings = @QueueBinding(
            value = @Queue(value = RabbitMQConfig.SFO_COMMAND_QUEUE, durable = "true", arguments = {
                    @Argument(name = "x-queue-type", value = "quorum"),
                    @Argument(name = "x-dead-letter-exchange", value = RabbitMQConfig.DLX),
                    @Argument(name = "x-dead-letter-routing-key", value = RabbitMQConfig.SFO_COMMAND_QUEUE)}),
            exchange = @Exchange(value = "sfo.commands", type = "direct"),
            key = {"airport.reserve-slot", "airport.release-slot"}))
    public void onCommand(SagaMessage command) {
        if (command == null || command.sagaId() == null || command.messageId() == null || command.flightId() == null
                || command.schemaVersion() != 1 || (command.type() != RESERVE_SLOT && command.type() != RELEASE_SLOT)) {
            throw new AmqpRejectAndDontRequeueException("Invalid SFO airport command");
        }
        try (var ignored = MDC.putCloseable("sagaId", command.sagaId().toString())) {
            Supplier<SagaMessage> operation = operationFor(command);
            SagaMessage reply = transactions.execute(status -> process(command, operation));
            log.info("SFO {} -> {}", command.type(), reply.type());
            publish(reply);
        }
    }

    private void publish(SagaMessage reply) {
        rabbit.convertAndSend("sfo.replies", reply.type().replyKey, reply, message -> {
            var properties = message.getMessageProperties();
            properties.setMessageId(reply.messageId().toString());
            properties.setCorrelationId(reply.sagaId().toString());
            if (reply.principal() != null) {
                properties.setHeader(SagaMessage.X_PRINCIPAL, reply.principal());
            }
            return message;
        });
    }

    private SagaMessage process(SagaMessage command, Supplier<SagaMessage> operation) {
        // Serialize first delivery and retries across replicas, including a retry with a new messageId.
        entityManager.createNativeQuery("""
                insert into sfo_airport_receipts (saga_id, flight_id) values (?1, ?2) on conflict do nothing
                """).setParameter(1, command.sagaId()).setParameter(2, command.flightId()).executeUpdate();
        var receipt = entityManager.find(SfoAirportReceipt.class, command.sagaId(), LockModeType.PESSIMISTIC_WRITE);
        return receipt.process(command, operation);
    }

    private Supplier<SagaMessage> operationFor(SagaMessage command) {
        if (command.type() == RELEASE_SLOT) {
            return () -> release(command);
        }
        String origin = command.payloadString("originIata");
        LocalDateTime departure = command.payloadTime("scheduledDeparture");
        return () -> reserve(command, origin, departure);
    }

    private SagaMessage release(SagaMessage command) {
        DepartureSlot slot = entityManager.find(DepartureSlot.class, command.sagaId());
        if (slot != null) {
            entityManager.remove(slot);
        }
        return command.reply(SLOT_RELEASED);
    }

    private SagaMessage reserve(SagaMessage command, String origin, LocalDateTime departure) {
        Airport airport = entityManager.find(Airport.class, origin, LockModeType.PESSIMISTIC_WRITE);
        if (airport == null || airport.getStatus() != AirportStatus.OPERATIONAL) {
            return command.reject(SLOT_REJECTED, "AIRPORT_NOT_OPERATIONAL");
        }
        if (!SfoDepartureHours.allows(airport.getOperationalHours(), departure.toLocalTime())) {
            return command.reject(SLOT_REJECTED, "CURFEW");
        }
        LocalDate date = departure.toLocalDate();
        boolean certified = airport.getCertifications().stream().anyMatch(c ->
                c.getStartsAt() != null && !date.isBefore(c.getStartsAt())
                        && c.getExpiresAt() != null && !date.isAfter(c.getExpiresAt()));
        if (!certified) {
            return command.reject(SLOT_REJECTED, "AIRPORT_NOT_CERTIFIED");
        }
        long occupied = entityManager.createQuery("""
                select count(s) from DepartureSlot s where s.origin = :origin and s.departure = :departure
                """, Long.class).setParameter("origin", origin).setParameter("departure", departure)
                .getSingleResult();
        if (occupied > 0) {
            return command.reject(SLOT_REJECTED, "SLOT_TAKEN");
        }

        entityManager.persist(new DepartureSlot(command.sagaId(), origin, departure));
        return command.reply(SLOT_RESERVED);
    }
}

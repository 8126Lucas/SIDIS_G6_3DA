package com.sidis.aircraftservice.Saga;

import com.sidis.aircraftservice.Aircraft.domain.AircraftEvent;
import com.sidis.aircraftservice.Aircraft.infrastructure.EventStoreImpl;
import com.sidis.aircraftservice.infrastructure.messaging.AfterCommitRabbitMqPublisher;
import com.sidis.aircraftservice.infrastructure.messaging.PrincipalPropagation;
import com.sidis.aircraftservice.infrastructure.messaging.RabbitMQConfig;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.annotation.Argument;
import org.springframework.amqp.rabbit.annotation.Exchange;
import org.springframework.amqp.rabbit.annotation.Queue;
import org.springframework.amqp.rabbit.annotation.QueueBinding;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

import static com.sidis.aircraftservice.Saga.SagaMessage.Type.*;

@Component
public class SfoAircraftListener {
    private static final Logger log = LoggerFactory.getLogger(SfoAircraftListener.class);
    private static final int TURNAROUND_MINUTES = 36;

    private final EntityManager entityManager;
    private final ApplicationEventPublisher eventPublisher;
    private final MessageConverter messageConverter;
    private final EventStoreImpl aircraft;

    public SfoAircraftListener(EntityManager entityManager, ApplicationEventPublisher eventPublisher,
                               MessageConverter messageConverter, EventStoreImpl aircraft) {
        this.entityManager = entityManager;
        this.eventPublisher = eventPublisher;
        this.messageConverter = messageConverter;
        this.aircraft = aircraft;
    }

    @Transactional
    @RabbitListener(bindings = @QueueBinding(
            value = @Queue(value = RabbitMQConfig.SFO_COMMAND_QUEUE, durable = "true", arguments = {
                    @Argument(name = "x-queue-type", value = "quorum"),
                    @Argument(name = "x-dead-letter-exchange", value = RabbitMQConfig.DLX),
                    @Argument(name = "x-dead-letter-routing-key", value = RabbitMQConfig.SFO_COMMAND_QUEUE)}),
            exchange = @Exchange(value = "sfo.commands", type = "direct"),
            key = "aircraft.reserve"))
    public void onCommand(SagaMessage command) {
        if (command == null || command.sagaId() == null || command.messageId() == null || command.flightId() == null
                || command.schemaVersion() != 1 || command.type() != RESERVE_AIRCRAFT) {
            throw new AmqpRejectAndDontRequeueException("Invalid SFO aircraft command");
        }
        try (var ignored = MDC.putCloseable("sagaId", command.sagaId().toString())) {
            SagaMessage reply = process(command);
            log.info("SFO {} -> {}", command.type(), reply.type());
            publish(reply);
        }
    }

    private void publish(SagaMessage reply) {
        var properties = new MessageProperties();
        properties.setMessageId(reply.messageId().toString());
        properties.setCorrelationId(reply.sagaId().toString());
        if (reply.principal() != null) {
            properties.setHeader(PrincipalPropagation.X_PRINCIPAL, reply.principal());
        }
        eventPublisher.publishEvent(new AfterCommitRabbitMqPublisher.PendingMessage(
                "sfo.replies", reply.type().replyKey, messageConverter.toMessage(reply, properties)));
    }

    private SagaMessage process(SagaMessage command) {
        String registration = command.payloadString("registrationNumber");
        LocalDateTime start = command.payloadTime("windowStart");
        LocalDateTime end = command.payloadTime("windowEnd");
        if (!end.isAfter(start)) {
            throw new AmqpRejectAndDontRequeueException("SFO windowEnd must be after windowStart");
        }

        // Serialize first delivery and retries across replicas, including a retry with a new messageId.
        entityManager.createNativeQuery("""
                insert into sfo_aircraft_receipts (saga_id, flight_id) values (?1, ?2) on conflict do nothing
                """).setParameter(1, command.sagaId()).setParameter(2, command.flightId()).executeUpdate();
        var receipt = entityManager.find(SfoAircraftReceipt.class, command.sagaId(), LockModeType.PESSIMISTIC_WRITE);
        return receipt.process(command, () -> reserve(command, registration, start, end));
    }

    private SagaMessage reserve(SagaMessage command, String registration, LocalDateTime start, LocalDateTime end) {
        // The first event is a stable lock shared by all bookings for this aircraft.
        var firstEvent = entityManager.createQuery("""
                select e from AircraftEvent e where e.aggregateId = :registration order by e.version
                """, AircraftEvent.class).setParameter("registration", registration)
                .setMaxResults(1).setLockMode(LockModeType.PESSIMISTIC_WRITE).getResultList();
        if (firstEvent.isEmpty() || !aircraft.load(registration).isReadyForFlight()) {
            return command.reject(AIRCRAFT_REJECTED, "AIRCRAFT_UNAVAILABLE");
        }
        long conflicts = entityManager.createQuery("""
                select count(b) from AircraftBooking b where b.registration = :registration
                and b.windowStart < :latest and b.windowEnd > :earliest
                """, Long.class).setParameter("registration", registration)
                .setParameter("earliest", start.minusMinutes(TURNAROUND_MINUTES))
                .setParameter("latest", end.plusMinutes(TURNAROUND_MINUTES)).getSingleResult();
        if (conflicts > 0) {
            return command.reject(AIRCRAFT_REJECTED, "TURNAROUND");
        }

        entityManager.persist(new AircraftBooking(command.sagaId(), registration, start, end));
        return command.reply(AIRCRAFT_RESERVED);
    }
}

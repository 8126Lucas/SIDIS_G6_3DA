package com.sidis.routeservice.Saga;

import com.sidis.routeservice.Route.domain.Route;
import com.sidis.routeservice.Route.infrastructure.RouteRepository;
import com.sidis.routeservice.infrastructure.messaging.RabbitMQConfig;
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

import static com.sidis.routeservice.Saga.SagaMessage.Type.*;

@Component
public class SfoRouteListener {
    private static final Logger log = LoggerFactory.getLogger(SfoRouteListener.class);

    private final EntityManager entityManager;
    private final TransactionTemplate transactions;
    private final RabbitTemplate rabbit;
    private final RouteRepository routes;

    public SfoRouteListener(EntityManager entityManager, TransactionTemplate transactions,
                             RabbitTemplate rabbit, RouteRepository routes) {
        this.entityManager = entityManager;
        this.transactions = transactions;
        this.rabbit = rabbit;
        this.routes = routes;
    }

    @RabbitListener(bindings = @QueueBinding(
            value = @Queue(value = RabbitMQConfig.SFO_COMMAND_QUEUE, durable = "true", arguments = {
                    @Argument(name = "x-queue-type", value = "quorum"),
                    @Argument(name = "x-dead-letter-exchange", value = RabbitMQConfig.DLX),
                    @Argument(name = "x-dead-letter-routing-key", value = RabbitMQConfig.SFO_COMMAND_QUEUE)}),
            exchange = @Exchange(value = "sfo.commands", type = "direct"),
            key = "route.validate"))
    public void onCommand(SagaMessage command) {
        if (command == null || command.sagaId() == null || command.messageId() == null || command.flightId() == null
                || command.schemaVersion() != 1 || command.type() != VALIDATE_ROUTE) {
            throw new AmqpRejectAndDontRequeueException("Invalid SFO route command");
        }
        try (var ignored = MDC.putCloseable("sagaId", command.sagaId().toString())) {
            long routeId = command.routeId();
            SagaMessage reply = transactions.execute(status -> process(command, routeId));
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

    private SagaMessage process(SagaMessage command, long routeId) {
        // Serialize first delivery and retries across replicas, including a retry with a new messageId.
        entityManager.createNativeQuery("""
                insert into sfo_route_receipts (saga_id, flight_id) values (?1, ?2) on conflict do nothing
                """).setParameter(1, command.sagaId()).setParameter(2, command.flightId()).executeUpdate();
        var receipt = entityManager.find(SfoRouteReceipt.class, command.sagaId(), LockModeType.PESSIMISTIC_WRITE);
        return receipt.process(command, () -> handle(command, routeId));
    }

    private SagaMessage handle(SagaMessage command, long routeId) {
        return routes.findById(routeId).filter(Route::isOperational).isPresent()
                ? command.reply(ROUTE_VALIDATED)
                : command.reject(ROUTE_REJECTED, "ROUTE_NOT_ACTIVE");
    }
}

package com.sidis.routeservice.Saga;

import com.sidis.routeservice.Route.domain.Route;
import com.sidis.routeservice.Route.infrastructure.RouteRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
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
            value = @Queue(value = "route-service.sfo.commands", durable = "true",
                    arguments = @Argument(name = "x-queue-type", value = "quorum")),
            exchange = @Exchange(value = "sfo.commands", type = "direct"),
            key = "route.validate"))
    public void onCommand(SagaMessage command) {
        if (command.sagaId() == null || command.messageId() == null || command.flightId() == null
                || command.schemaVersion() != 1 || command.type() != VALIDATE_ROUTE) {
            throw new AmqpRejectAndDontRequeueException("Invalid SFO route command");
        }
        SagaMessage reply = transactions.execute(status -> process(command));
        rabbit.convertAndSend("sfo.replies", reply.type().replyKey, reply, message -> {
            var properties = message.getMessageProperties();
            properties.setMessageId(reply.messageId().toString());
            properties.setCorrelationId(reply.sagaId().toString());
            if (reply.principal() != null) {
                properties.setHeader("x-principal", reply.principal());
            }
            return message;
        });
    }

    private SagaMessage process(SagaMessage command) {
        // Serialize first delivery and retries across replicas, including a retry with a new messageId.
        entityManager.createNativeQuery("""
                insert into sfo_route_receipts (saga_id, flight_id) values (?1, ?2) on conflict do nothing
                """).setParameter(1, command.sagaId()).setParameter(2, command.flightId()).executeUpdate();
        var receipt = entityManager.find(SfoRouteReceipt.class, command.sagaId(), LockModeType.PESSIMISTIC_WRITE);
        return receipt.process(command, () -> handle(command));
    }

    private SagaMessage handle(SagaMessage command) {
        Long routeId = Long.valueOf(command.payloadString("routeId"));
        return routes.findById(routeId).filter(Route::isOperational).isPresent()
                ? command.reply(ROUTE_VALIDATED)
                : command.reject(ROUTE_REJECTED, "ROUTE_NOT_ACTIVE");
    }
}

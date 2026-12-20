package com.sidis.aircraftservice.infrastructure.messaging;

import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

@Component
public class AfterCommitRabbitMqPublisher {

    public record PendingMessage(String exchange, String routingKey, Object payload) {}

    private final RabbitTemplate rabbitTemplate;

    public AfterCommitRabbitMqPublisher(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void onPendingMessage(PendingMessage message) {
        rabbitTemplate.convertAndSend(
                message.exchange(),
                message.routingKey(),
                message.payload()
        );
    }
}
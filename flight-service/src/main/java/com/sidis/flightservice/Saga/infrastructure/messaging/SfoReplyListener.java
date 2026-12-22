package com.sidis.flightservice.Saga.infrastructure.messaging;

import com.sidis.flightservice.Saga.application.SfoSagaOrchestrator;
import com.sidis.flightservice.Saga.domain.SagaMessage;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

/**
 * Receives the replies of the SFO participants and hands them to the orchestrator.
 * On an optimistic-lock conflict the listener retries against the latest state. Exhausted
 * deliveries are rejected to the reply DLQ for diagnosis.
 */
@Component
public class SfoReplyListener {

    private final SfoSagaOrchestrator orchestrator;

    public SfoReplyListener(SfoSagaOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    @RabbitListener(queues = SagaMessagingConfig.REPLY_QUEUE,
            containerFactory = SagaMessagingConfig.SAGA_LISTENER_FACTORY)
    public void onReply(SagaMessage reply) {
        orchestrator.handleReply(reply);
    }
}

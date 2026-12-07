package com.sidis.flightservice.Saga.infrastructure.messaging;

import com.sidis.flightservice.Saga.domain.SagaMessage;
import com.sidis.flightservice.infrastructure.messaging.PrincipalPropagation;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Sends SFO commands only after the local transaction that changed the Saga state has committed,
 * so a command is never sent for a state that was rolled back.
 *
 * <p>If the process crashes after the commit and before the send, the command is lost, but the Saga
 * state says which command is pending and {@code SagaStuckRetrier} sends it again. A transactional
 * outbox would remove this window; it is listed as a future improvement in the ADR.</p>
 */
@Component
public class SagaCommandPublisher {

    private static final Logger log = LoggerFactory.getLogger(SagaCommandPublisher.class);

    private final RabbitTemplate rabbitTemplate;

    public SagaCommandPublisher(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
    }

    public void sendAfterCommit(SagaMessage command) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    send(command);
                }
            });
        } else {
            send(command);
        }
    }

    private void send(SagaMessage command) {
        try {
            rabbitTemplate.convertAndSend(
                    SagaMessagingConfig.COMMANDS_EXCHANGE,
                    command.type().routingKey(),
                    command,
                    message -> {
                        MessageProperties props = message.getMessageProperties();
                        props.setMessageId(command.messageId().toString());
                        props.setCorrelationId(command.sagaId().toString());
                        if (command.principal() != null) {
                            // same header as the rest of the system (ADR-006): who started the Saga
                            props.setHeader(PrincipalPropagation.X_PRINCIPAL, command.principal());
                        }
                        return message;
                    });
            log.info("SFO command sent sagaId={} type={} messageId={}",
                    command.sagaId(), command.type(), command.messageId());
        } catch (RuntimeException e) {
            // The state is already committed; the retrier will resend the pending command.
            log.warn("SFO command not sent sagaId={} type={}: {}",
                    command.sagaId(), command.type(), e.getMessage());
        }
    }
}

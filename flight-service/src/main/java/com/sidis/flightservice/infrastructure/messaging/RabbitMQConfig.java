package com.sidis.flightservice.infrastructure.messaging;

import com.sidis.flightservice.Saga.infrastructure.messaging.SagaMessagingConfig;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.*;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.boot.autoconfigure.amqp.RabbitProperties;
import org.springframework.boot.autoconfigure.amqp.RabbitRetryTemplateCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.retry.policy.SimpleRetryPolicy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Configuration
public class RabbitMQConfig {
    public static final String DLX = "sidis.dlx";

    public static final String FLIGHT_EXCHANGE = "flight.exchange";
    public static final String FLIGHT_SYNC_QUEUE = "flight.sync.queue";
    public static final String FLIGHT_UPDATED_KEY = "flight.event.updated";

    @Bean
    public TopicExchange flightExchange() {
        return new TopicExchange(FLIGHT_EXCHANGE, true, false);
    }

    @Bean
    public Queue flightSyncQueue() {
        return QueueBuilder.durable(FLIGHT_SYNC_QUEUE).singleActiveConsumer()
                .deadLetterExchange(DLX).deadLetterRoutingKey(FLIGHT_SYNC_QUEUE).build();
    }

    @Bean
    public Declarables deadLetters() {
        DirectExchange exchange = new DirectExchange(DLX);
        List<Declarable> declarations = new ArrayList<>();
        declarations.add(exchange);
        for (String source : List.of(FLIGHT_SYNC_QUEUE, SagaMessagingConfig.REPLY_QUEUE,
                SagaMessagingConfig.ROUTE_COMMAND_QUEUE, SagaMessagingConfig.AIRPORT_COMMAND_QUEUE,
                SagaMessagingConfig.AIRCRAFT_COMMAND_QUEUE)) {
            Queue dlq = QueueBuilder.durable(source + ".dlq").quorum().build();
            declarations.add(dlq);
            declarations.add(BindingBuilder.bind(dlq).to(exchange).with(source));
        }
        return new Declarables(declarations);
    }

    @Bean
    public RabbitRetryTemplateCustomizer listenerRetryPolicy(RabbitProperties properties) {
        return (target, template) -> {
            if (target == RabbitRetryTemplateCustomizer.Target.LISTENER) {
                int attempts = properties.getListener().getSimple().getRetry().getMaxAttempts();
                // Look through listener wrappers. Invalid messages cannot recover on another attempt.
                template.setRetryPolicy(new SimpleRetryPolicy(attempts, Map.of(
                        AmqpRejectAndDontRequeueException.class, false,
                        org.springframework.amqp.support.converter.MessageConversionException.class, false,
                        org.springframework.messaging.converter.MessageConversionException.class, false), true, true));
            }
        };
    }

    @Bean
    public Binding flightSyncBinding() {
        return BindingBuilder
                .bind(flightSyncQueue())
                .to(flightExchange())
                .with(FLIGHT_UPDATED_KEY);
    }

    @Bean
    public MessageConverter flightMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}

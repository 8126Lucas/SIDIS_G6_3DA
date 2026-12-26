package com.sidis.aircraftservice.infrastructure.messaging;

import io.github.resilience4j.core.IntervalFunction;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.amqp.RabbitProperties;
import org.springframework.boot.autoconfigure.amqp.RabbitRetryTemplateCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.retry.backoff.ExponentialBackOffPolicy;
import org.springframework.retry.policy.SimpleRetryPolicy;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Configuration
public class RabbitMQConfig {
    public static final String DLX = "sidis.dlx";
    public static final String SFO_COMMAND_QUEUE = "aircraft-service.sfo.commands";

    public static final String AIRCRAFT_EXCHANGE_NAME = "aircraft.exchange";
    public static final String AIRCRAFT_SYNC_QUEUE = "aircraft.sync.queue";
    public static final String AIRCRAFT_ROUTING_KEY = "aircraft.event.#";

    public static final String MODEL_EXCHANGE_NAME = "aircraftmodel.exchange";
    public static final String MODEL_SYNC_QUEUE = "aircraftmodel.sync.queue";
    public static final String MODEL_ROUTING_KEY = "aircraftmodel.event.#";

    // Exchange
    @Bean
    public TopicExchange aircraftExchange() {
        return new TopicExchange(AIRCRAFT_EXCHANGE_NAME);
    }
    @Bean
    public TopicExchange aircraftModelExchange() { return new TopicExchange(MODEL_EXCHANGE_NAME); }

    // Queue
    @Bean
    public Queue aircraftSyncQueue() {
        return syncQueue(AIRCRAFT_SYNC_QUEUE);
    }
    @Bean
    public Queue aircraftModelSyncQueue() {
        return syncQueue(MODEL_SYNC_QUEUE);
    }

    private Queue syncQueue(String name) {
        return QueueBuilder.durable(name).deadLetterExchange(DLX).deadLetterRoutingKey(name).build();
    }

    @Bean
    public Declarables deadLetters() {
        DirectExchange exchange = new DirectExchange(DLX);
        List<Declarable> declarations = new ArrayList<>();
        declarations.add(exchange);
        for (String source : List.of(AIRCRAFT_SYNC_QUEUE, MODEL_SYNC_QUEUE, SFO_COMMAND_QUEUE)) {
            Queue dlq = QueueBuilder.durable(source + ".dlq").quorum().build();
            declarations.add(dlq);
            declarations.add(BindingBuilder.bind(dlq).to(exchange).with(source));
        }
        return new Declarables(declarations);
    }

    @Bean
    public RabbitRetryTemplateCustomizer listenerRetryPolicy(RabbitProperties properties,
            @Value("${resilience4j.retry.configs.default.randomized-wait-factor}") double jitter) {
        return (target, template) -> {
            if (target == RabbitRetryTemplateCustomizer.Target.LISTENER) {
                var retry = properties.getListener().getSimple().getRetry();
                var backoff = new ExponentialBackOffPolicy();
                backoff.setInitialInterval(retry.getInitialInterval().toMillis());
                backoff.setMultiplier(retry.getMultiplier());
                backoff.setMaxInterval(retry.getMaxInterval().toMillis());
                backoff.setSleeper(delay -> Thread.sleep(IntervalFunction.ofRandomized(delay, jitter).apply(1)));
                template.setBackOffPolicy(backoff);
                // Look through listener wrappers. Invalid messages cannot recover on another attempt.
                template.setRetryPolicy(new SimpleRetryPolicy(retry.getMaxAttempts(), Map.of(
                        AmqpRejectAndDontRequeueException.class, false,
                        org.springframework.amqp.support.converter.MessageConversionException.class, false,
                        org.springframework.messaging.converter.MessageConversionException.class, false), true, true));
            }
        };
    }

    @Bean
    public Binding aircraftBindingSyncQueue(Queue aircraftSyncQueue, TopicExchange aircraftExchange) {
        return BindingBuilder
                .bind(aircraftSyncQueue)
                .to(aircraftExchange)
                .with(AIRCRAFT_ROUTING_KEY);
    }
    @Bean
    public Binding aircraftModelBindingSyncQueue(Queue aircraftModelSyncQueue, TopicExchange aircraftModelExchange) {
        return BindingBuilder
                .bind(aircraftModelSyncQueue)
                .to(aircraftModelExchange)
                .with(MODEL_ROUTING_KEY);
    }

    // JSON Converter
    @Bean
    public MessageConverter jsonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    // RabbitMQ Template
    @Bean
    public AmqpTemplate amqpTemplate(ConnectionFactory connectionFactory) {
        RabbitTemplate rabbitTemplate = new RabbitTemplate(connectionFactory);
        rabbitTemplate.setMessageConverter(jsonMessageConverter());
        rabbitTemplate.addBeforePublishPostProcessors(PrincipalPropagation.addPrincipalHeader());
        // Tracing (#60): o publish gera um span e escreve o traceparent nos headers da mensagem,
        // para o consumer continuar o mesmo trace (este template não vem do auto-config do Boot)
        rabbitTemplate.setObservationEnabled(true);
        return rabbitTemplate;
    }
}
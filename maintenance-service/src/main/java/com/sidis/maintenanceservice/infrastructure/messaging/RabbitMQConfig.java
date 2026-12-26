package com.sidis.maintenanceservice.infrastructure.messaging;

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

    public static final String MAINTENANCE_EXCHANGE_NAME = "maintenance.exchange";
    public static final String MAINTENANCE_SYNC_QUEUE = "maintenance.sync.queue";
    public static final String MAINTENANCE_ROUTING_KEY = "maintenance.event.#";

    public static final String TEMPLATE_EXCHANGE_NAME = "maintenancetemplate.exchange";
    public static final String TEMPLATE_SYNC_QUEUE = "maintenancetemplate.sync.queue";
    public static final String TEMPLATE_ROUTING_KEY = "maintenancetemplate.event.#";

    // Exchange
    @Bean
    public TopicExchange maintenanceExchange() {
        return new TopicExchange(MAINTENANCE_EXCHANGE_NAME);
    }
    @Bean
    public TopicExchange maintenanceTemplateExchange() { return new TopicExchange(TEMPLATE_EXCHANGE_NAME); }

    // Queue
    @Bean
    public Queue maintenanceSyncQueue() {
        return syncQueue(MAINTENANCE_SYNC_QUEUE);
    }
    @Bean
    public Queue maintenanceTemplateSyncQueue() {
        return syncQueue(TEMPLATE_SYNC_QUEUE);
    }

    private Queue syncQueue(String name) {
        return QueueBuilder.durable(name).deadLetterExchange(DLX).deadLetterRoutingKey(name).build();
    }

    @Bean
    public Declarables deadLetters() {
        DirectExchange exchange = new DirectExchange(DLX);
        List<Declarable> declarations = new ArrayList<>();
        declarations.add(exchange);
        for (String source : List.of(MAINTENANCE_SYNC_QUEUE, TEMPLATE_SYNC_QUEUE)) {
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
    public Binding maintenanceBindingSyncQueue(Queue maintenanceSyncQueue, TopicExchange maintenanceExchange) {
        return BindingBuilder
                .bind(maintenanceSyncQueue)
                .to(maintenanceExchange)
                .with(MAINTENANCE_ROUTING_KEY);
    }
    @Bean
    public Binding maintenanceTemplateBindingSyncQueue(Queue maintenanceTemplateSyncQueue, TopicExchange maintenanceTemplateExchange) {
        return BindingBuilder
                .bind(maintenanceTemplateSyncQueue)
                .to(maintenanceTemplateExchange)
                .with(TEMPLATE_ROUTING_KEY);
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
        // Tracing (#60): o publish gera um span e escreve o traceparent nos headers da mensagem,
        // para o consumer continuar o mesmo trace (este template não vem do auto-config do Boot)
        rabbitTemplate.setObservationEnabled(true);
        return rabbitTemplate;
    }
}
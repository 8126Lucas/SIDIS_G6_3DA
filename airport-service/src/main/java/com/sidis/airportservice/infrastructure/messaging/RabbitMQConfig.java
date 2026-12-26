package com.sidis.airportservice.infrastructure.messaging;

import io.github.resilience4j.core.IntervalFunction;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.*;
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
    public static final String SFO_COMMAND_QUEUE = "airport-service.sfo.commands";

    public static final String AIRPORT_EXCHANGE = "airport.exchange";
    public static final String AIRPORT_SYNC_QUEUE = "airport.sync.queue";
    public static final String AIRPORT_UPDATED_KEY = "airport.event.updated";

    @Bean
    public TopicExchange airportExchange() {
        return new TopicExchange(AIRPORT_EXCHANGE, true, false);
    }

    @Bean
    public Queue airportSyncQueue() {
        return QueueBuilder.durable(AIRPORT_SYNC_QUEUE).singleActiveConsumer()
                .deadLetterExchange(DLX).deadLetterRoutingKey(AIRPORT_SYNC_QUEUE).build();
    }

    @Bean
    public Declarables deadLetters() {
        DirectExchange exchange = new DirectExchange(DLX);
        List<Declarable> declarations = new ArrayList<>();
        declarations.add(exchange);
        for (String source : List.of(AIRPORT_SYNC_QUEUE, SFO_COMMAND_QUEUE)) {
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
    public Binding airportSyncBinding() {
        return BindingBuilder
                .bind(airportSyncQueue())
                .to(airportExchange())
                .with(AIRPORT_UPDATED_KEY);
    }

    @Bean
    public MessageConverter airportMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}
package com.sidis.routeservice.infrastructure.messaging;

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
    public static final String SFO_COMMAND_QUEUE = "route-service.sfo.commands";

    public static final String ROUTE_EXCHANGE = "route.exchange";
    public static final String ROUTE_SYNC_QUEUE = "route.sync.queue";
    public static final String ROUTE_UPDATED_KEY = "route.event.updated";

    @Bean
    public TopicExchange routeExchange() {
        return new TopicExchange(ROUTE_EXCHANGE, true, false);
    }

    @Bean
    public Queue routeSyncQueue() {
        return QueueBuilder.durable(ROUTE_SYNC_QUEUE).singleActiveConsumer()
                .deadLetterExchange(DLX).deadLetterRoutingKey(ROUTE_SYNC_QUEUE).build();
    }

    @Bean
    public Declarables deadLetters() {
        DirectExchange exchange = new DirectExchange(DLX);
        List<Declarable> declarations = new ArrayList<>();
        declarations.add(exchange);
        for (String source : List.of(ROUTE_SYNC_QUEUE, SFO_COMMAND_QUEUE)) {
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
    public Binding routeSyncBinding() {
        return BindingBuilder
                .bind(routeSyncQueue())
                .to(routeExchange())
                .with(ROUTE_UPDATED_KEY);
    }

    @Bean
    public MessageConverter routeMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }
}

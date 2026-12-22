package com.sidis.flightservice.Saga.infrastructure.messaging;

import com.sidis.flightservice.Saga.domain.SagaMessageType;
import com.sidis.flightservice.infrastructure.messaging.RabbitMQConfig;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.boot.autoconfigure.amqp.SimpleRabbitListenerContainerFactoryConfigurer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * RabbitMQ topology of the SFO Saga.
 *
 * <ul>
 *   <li>{@code sfo.commands} (direct): orchestrator → participants, one queue per participant;</li>
 *   <li>{@code sfo.replies} (topic): participants → orchestrator, a single queue shared by all
 *       flight-service replicas (competing consumers; the Saga state is in the shared database).</li>
 * </ul>
 * The participant queues are also declared here so that a command is never dropped because the
 * participant has not started yet. Participants must declare them with exactly the same arguments.
 * Quorum queues are the replicated queue type and survive the broker restart of experiment F1.
 * The queue name routes rejected deliveries to a dedicated DLQ declared in RabbitMQConfig.
 */
@Configuration
@EnableScheduling
public class SagaMessagingConfig {

    public static final String COMMANDS_EXCHANGE = "sfo.commands";
    public static final String REPLIES_EXCHANGE = "sfo.replies";

    public static final String REPLY_QUEUE = "flight-service.sfo.replies";
    public static final String ROUTE_COMMAND_QUEUE = "route-service.sfo.commands";
    public static final String AIRPORT_COMMAND_QUEUE = "airport-service.sfo.commands";
    public static final String AIRCRAFT_COMMAND_QUEUE = "aircraft-service.sfo.commands";

    public static final String SAGA_LISTENER_FACTORY = "sagaListenerContainerFactory";

    @Bean
    public DirectExchange sfoCommandsExchange() {
        return new DirectExchange(COMMANDS_EXCHANGE, true, false);
    }

    @Bean
    public TopicExchange sfoRepliesExchange() {
        return new TopicExchange(REPLIES_EXCHANGE, true, false);
    }

    // ---------- reply queue (consumed by flight-service) ----------

    @Bean
    public Queue sfoReplyQueue() {
        return sagaQueue(REPLY_QUEUE);
    }

    private Queue sagaQueue(String name) {
        return QueueBuilder.durable(name).quorum()
                .deadLetterExchange(RabbitMQConfig.DLX).deadLetterRoutingKey(name).build();
    }

    @Bean
    public Binding sfoReplyBinding() {
        return BindingBuilder.bind(sfoReplyQueue()).to(sfoRepliesExchange()).with("reply.#");
    }

    // ---------- participant command queues ----------

    @Bean
    public Queue routeCommandQueue() {
        return sagaQueue(ROUTE_COMMAND_QUEUE);
    }

    @Bean
    public Queue airportCommandQueue() {
        return sagaQueue(AIRPORT_COMMAND_QUEUE);
    }

    @Bean
    public Queue aircraftCommandQueue() {
        return sagaQueue(AIRCRAFT_COMMAND_QUEUE);
    }

    @Bean
    public Binding routeValidateBinding() {
        return bindCommand(routeCommandQueue(), SagaMessageType.VALIDATE_ROUTE);
    }

    @Bean
    public Binding airportReserveSlotBinding() {
        return bindCommand(airportCommandQueue(), SagaMessageType.RESERVE_SLOT);
    }

    @Bean
    public Binding airportReleaseSlotBinding() {
        return bindCommand(airportCommandQueue(), SagaMessageType.RELEASE_SLOT);
    }

    @Bean
    public Binding aircraftReserveBinding() {
        return bindCommand(aircraftCommandQueue(), SagaMessageType.RESERVE_AIRCRAFT);
    }

    private Binding bindCommand(Queue queue, SagaMessageType type) {
        return BindingBuilder.bind(queue).to(sfoCommandsExchange()).with(type.routingKey());
    }

    // ---------- listener factory ----------

    /**
     * Converts every incoming message to the type of the listener parameter ({@code SagaMessage}),
     * ignoring the {@code __TypeId__} header written by the sender, whose Java class does not exist here.
     */
    @Bean(SAGA_LISTENER_FACTORY)
    public SimpleRabbitListenerContainerFactory sagaListenerContainerFactory(
            ConnectionFactory connectionFactory,
            SimpleRabbitListenerContainerFactoryConfigurer configurer) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        configurer.configure(factory, connectionFactory);
        Jackson2JsonMessageConverter converter = new Jackson2JsonMessageConverter();
        converter.setAlwaysConvertToInferredType(true);
        factory.setMessageConverter(converter);
        return factory;
    }
}

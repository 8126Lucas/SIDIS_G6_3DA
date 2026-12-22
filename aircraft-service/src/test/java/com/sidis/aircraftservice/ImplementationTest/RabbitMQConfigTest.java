package com.sidis.aircraftservice.ImplementationTest;

import com.sidis.aircraftservice.Saga.SagaMessage;
import com.sidis.aircraftservice.Saga.SfoAircraftListener;
import com.sidis.aircraftservice.infrastructure.messaging.RabbitMQConfig;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.annotation.Argument;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class RabbitMQConfigTest {
    private final RabbitMQConfig config = new RabbitMQConfig();

    @Test
    void shouldConfigureAircraftExchange() {
        TopicExchange exchange = config.aircraftExchange();
        assertThat(exchange.getName()).isEqualTo(RabbitMQConfig.AIRCRAFT_EXCHANGE_NAME);
    }

    @Test
    void shouldConfigureAircraftModelExchange() {
        TopicExchange exchange = config.aircraftModelExchange();
        assertThat(exchange.getName()).isEqualTo(RabbitMQConfig.MODEL_EXCHANGE_NAME);
    }

    @Test
    void shouldConfigureAircraftQueue() {
        Queue queue = config.aircraftSyncQueue();
        assertThat(queue.getName()).isEqualTo(RabbitMQConfig.AIRCRAFT_SYNC_QUEUE);
        assertThat(queue.isDurable()).isTrue();
    }

    @Test
    void shouldConfigureAircraftModelQueue() {
        Queue queue = config.aircraftModelSyncQueue();
        assertThat(queue.getName()).isEqualTo(RabbitMQConfig.MODEL_SYNC_QUEUE);
        assertThat(queue.isDurable()).isTrue();
    }

    @Test
    void shouldConfigureAircraftBinding() {
        Binding binding = config.aircraftBindingSyncQueue(
                config.aircraftSyncQueue(),
                config.aircraftExchange()
        );
        assertThat(binding.getDestination()).isEqualTo(RabbitMQConfig.AIRCRAFT_SYNC_QUEUE);
        assertThat(binding.getExchange()).isEqualTo(RabbitMQConfig.AIRCRAFT_EXCHANGE_NAME);
        assertThat(binding.getRoutingKey()).isEqualTo(RabbitMQConfig.AIRCRAFT_ROUTING_KEY);
    }

    @Test
    void shouldConfigureAircraftModelBinding() {
        Binding binding = config.aircraftModelBindingSyncQueue(
                config.aircraftModelSyncQueue(),
                config.aircraftModelExchange()
        );

        assertThat(binding.getDestination()).isEqualTo(RabbitMQConfig.MODEL_SYNC_QUEUE);
        assertThat(binding.getExchange()).isEqualTo(RabbitMQConfig.MODEL_EXCHANGE_NAME);
        assertThat(binding.getRoutingKey()).isEqualTo(RabbitMQConfig.MODEL_ROUTING_KEY);
    }

    @Test
    void shouldRouteRejectedMessagesToSeparateDeadLetterQueues() {
        for (Queue queue : List.of(config.aircraftSyncQueue(), config.aircraftModelSyncQueue())) {
            assertThat(queue.getArguments()).containsEntry("x-dead-letter-exchange", "sidis.dlx")
                    .containsEntry("x-dead-letter-routing-key", queue.getName());
        }

        var topology = config.deadLetters();
        assertThat(topology.getDeclarablesByType(DirectExchange.class)).singleElement()
                .satisfies(exchange -> assertThat(exchange.getName()).isEqualTo("sidis.dlx"));
        for (String source : List.of("aircraft.sync.queue", "aircraftmodel.sync.queue", "aircraft-service.sfo.commands")) {
            assertThat(topology.getDeclarablesByType(Queue.class))
                    .filteredOn(queue -> queue.getName().equals(source + ".dlq")).singleElement()
                    .satisfies(queue -> {
                        assertThat(queue.isDurable()).isTrue();
                        assertThat(queue.getArguments()).doesNotContainKey("x-dead-letter-exchange");
                    });
            assertThat(topology.getDeclarablesByType(Binding.class)).anyMatch(binding ->
                    binding.getExchange().equals("sidis.dlx") && binding.getRoutingKey().equals(source)
                            && binding.getDestination().equals(source + ".dlq"));
        }
    }

    @Test
    void shouldDeadLetterRejectedSagaCommands() throws NoSuchMethodException {
        var queue = SfoAircraftListener.class.getMethod("onCommand", SagaMessage.class)
                .getAnnotation(RabbitListener.class).bindings()[0].value();
        var arguments = Arrays.stream(queue.arguments()).collect(Collectors.toMap(Argument::name, Argument::value));
        assertThat(queue.value()).isEqualTo("aircraft-service.sfo.commands");
        assertThat(arguments).containsEntry("x-queue-type", "quorum")
                .containsEntry("x-dead-letter-exchange", "sidis.dlx")
                .containsEntry("x-dead-letter-routing-key", queue.value());
    }

    @Test
    void shouldConfigureJsonMessageConverter() {
        assertThat(config.jsonMessageConverter()).isInstanceOf(Jackson2JsonMessageConverter.class);
    }
}
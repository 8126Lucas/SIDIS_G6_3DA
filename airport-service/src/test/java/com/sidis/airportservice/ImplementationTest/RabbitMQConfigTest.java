package com.sidis.airportservice.ImplementationTest;

import com.sidis.airportservice.Saga.SagaMessage;
import com.sidis.airportservice.Saga.SfoAirportListener;
import com.sidis.airportservice.infrastructure.messaging.RabbitMQConfig;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.annotation.Argument;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

class RabbitMQConfigTest {
    private RabbitMQConfig rabbitMQConfig;
    @BeforeEach
    void setUp() {
        rabbitMQConfig = new RabbitMQConfig();
    }

    @Test
    void shouldCreateAirportExchange() {
        TopicExchange exchange = rabbitMQConfig.airportExchange();
        assertNotNull(exchange);
        assertEquals("airport.exchange", exchange.getName());
        assertTrue(exchange.isDurable());
        assertFalse(exchange.isAutoDelete());
    }

    @Test
    void shouldCreateAirportSyncQueue() {
        Queue queue = rabbitMQConfig.airportSyncQueue();
        assertNotNull(queue);
        assertEquals("airport.sync.queue", queue.getName());
        assertTrue(queue.isDurable());
        assertFalse(queue.isExclusive());
        assertFalse(queue.isAutoDelete());
        assertEquals(true, queue.getArguments().get("x-single-active-consumer"));
    }

    @Test
    void shouldCreateAirportSyncBinding() {
        Binding binding = rabbitMQConfig.airportSyncBinding();
        assertNotNull(binding);
        assertEquals("airport.sync.queue", binding.getDestination());
        assertEquals("airport.exchange", binding.getExchange());
        assertEquals("airport.event.updated", binding.getRoutingKey());
        assertEquals(Binding.DestinationType.QUEUE, binding.getDestinationType());
    }

    @Test
    void shouldRouteRejectedMessagesToSeparateDeadLetterQueues() {
        Queue sync = rabbitMQConfig.airportSyncQueue();
        assertEquals("sidis.dlx", sync.getArguments().get("x-dead-letter-exchange"));
        assertEquals(sync.getName(), sync.getArguments().get("x-dead-letter-routing-key"));

        var topology = rabbitMQConfig.deadLetters();
        assertEquals("sidis.dlx", topology.getDeclarablesByType(DirectExchange.class).getFirst().getName());
        for (String source : List.of("airport.sync.queue", "airport-service.sfo.commands")) {
            Queue dlq = topology.getDeclarablesByType(Queue.class).stream()
                    .filter(queue -> queue.getName().equals(source + ".dlq")).findFirst().orElseThrow();
            assertTrue(dlq.isDurable());
            assertFalse(dlq.getArguments().containsKey("x-dead-letter-exchange"));
            assertTrue(topology.getDeclarablesByType(Binding.class).stream().anyMatch(binding ->
                    binding.getExchange().equals("sidis.dlx") && binding.getRoutingKey().equals(source)
                            && binding.getDestination().equals(dlq.getName())));
        }
    }

    @Test
    void shouldDeadLetterRejectedSagaCommands() throws NoSuchMethodException {
        var queue = SfoAirportListener.class.getMethod("onCommand", SagaMessage.class)
                .getAnnotation(RabbitListener.class).bindings()[0].value();
        var arguments = Arrays.stream(queue.arguments()).collect(Collectors.toMap(Argument::name, Argument::value));
        assertEquals("airport-service.sfo.commands", queue.value());
        assertEquals("quorum", arguments.get("x-queue-type"));
        assertEquals("sidis.dlx", arguments.get("x-dead-letter-exchange"));
        assertEquals(queue.value(), arguments.get("x-dead-letter-routing-key"));
    }

    @Test
    void shouldCreateJacksonMessageConverter() {
        MessageConverter converter = rabbitMQConfig.airportMessageConverter();
        assertNotNull(converter);
        assertInstanceOf(Jackson2JsonMessageConverter.class, converter);
    }
}

package com.sidis.flightservice.ImplementationTest;

import com.sidis.flightservice.Saga.infrastructure.messaging.SagaMessagingConfig;
import com.sidis.flightservice.infrastructure.messaging.RabbitMQConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RabbitMQConfigTest {
    private RabbitMQConfig rabbitMQConfig;

    @BeforeEach
    void setUp() {
        rabbitMQConfig = new RabbitMQConfig();
    }

    @Test
    void shouldCreateFlightExchange() {
        TopicExchange exchange = rabbitMQConfig.flightExchange();
        assertNotNull(exchange);
        assertEquals(RabbitMQConfig.FLIGHT_EXCHANGE, exchange.getName());
        assertTrue(exchange.isDurable());
        assertFalse(exchange.isAutoDelete());
    }

    @Test
    void shouldCreateFlightSyncQueue() {
        Queue queue = rabbitMQConfig.flightSyncQueue();
        assertNotNull(queue);
        assertEquals(RabbitMQConfig.FLIGHT_SYNC_QUEUE, queue.getName());
        assertTrue(queue.isDurable());
        assertFalse(queue.isExclusive());
        assertFalse(queue.isAutoDelete());
        assertEquals(true, queue.getArguments().get("x-single-active-consumer"));
    }

    @Test
    void shouldRouteRejectedProjectionsAndSagaMessagesToTheirOwnQueues() {
        var saga = new SagaMessagingConfig();
        var topology = rabbitMQConfig.deadLetters();
        for (Queue source : List.of(rabbitMQConfig.flightSyncQueue(), saga.sfoReplyQueue(),
                saga.aircraftCommandQueue(), saga.airportCommandQueue(), saga.routeCommandQueue())) {
            String name = source.getName();
            assertEquals("sidis.dlx", source.getArguments().get("x-dead-letter-exchange"));
            assertEquals(name, source.getArguments().get("x-dead-letter-routing-key"));
            assertTrue(topology.getDeclarablesByType(Binding.class).stream().anyMatch(binding ->
                    binding.getExchange().equals("sidis.dlx") && binding.getRoutingKey().equals(name)
                            && binding.getDestination().equals(name + ".dlq")));
            var target = topology.getDeclarablesByType(Queue.class).stream()
                    .filter(queue -> queue.getName().equals(name + ".dlq")).findFirst().orElseThrow();
            assertTrue(target.isDurable());
            assertEquals("quorum", target.getArguments().get("x-queue-type"));
            assertFalse(target.getArguments().containsKey("x-dead-letter-exchange"));
        }
    }

    @Test
    void shouldCreateFlightSyncBinding() {
        Binding binding = rabbitMQConfig.flightSyncBinding();
        assertNotNull(binding);
        assertEquals(RabbitMQConfig.FLIGHT_SYNC_QUEUE, binding.getDestination());
        assertEquals(Binding.DestinationType.QUEUE, binding.getDestinationType());
        assertEquals(RabbitMQConfig.FLIGHT_EXCHANGE, binding.getExchange());
        assertEquals(RabbitMQConfig.FLIGHT_UPDATED_KEY, binding.getRoutingKey());
    }

    @Test
    void shouldCreateFlightMessageConverter() {
        MessageConverter converter = rabbitMQConfig.flightMessageConverter();
        assertNotNull(converter);
        assertInstanceOf(Jackson2JsonMessageConverter.class, converter);
    }
}

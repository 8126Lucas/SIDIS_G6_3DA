package com.sidis.flightservice.infrastructure.messaging;

import com.sidis.flightservice.Flight.domain.FlightReadModel;
import com.sidis.flightservice.Flight.infrastructure.FlightReadRepository;
import com.sidis.flightservice.Saga.application.SfoSagaOrchestrator;
import com.sidis.flightservice.Saga.domain.SagaMessage;
import com.sidis.flightservice.Saga.domain.SagaMessageType;
import com.sidis.flightservice.Saga.infrastructure.messaging.SagaMessagingConfig;
import com.sidis.flightservice.Saga.infrastructure.messaging.SfoReplyListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.PropertySource;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import static com.sidis.flightservice.Saga.infrastructure.messaging.SagaMessagingConfig.*;
import static com.sidis.flightservice.infrastructure.messaging.RabbitMQConfig.*;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Run against a disposable local RabbitMQ instance with an empty default virtual host. */
@EnabledIfEnvironmentVariable(named = "SIDIS_TEST_RABBIT_PORT", matches = "[0-9]+")
class DeadLetterIntegrationTest {
    @TestConfiguration(proxyBeanMethods = false)
    @PropertySource("classpath:application.properties")
    @Import({RabbitMQConfig.class, SagaMessagingConfig.class, FlightRedisProjector.class, SfoReplyListener.class})
    static class Messaging {}

    private final FlightReadRepository flights = mock(FlightReadRepository.class);
    private final SfoSagaOrchestrator orchestrator = mock(SfoSagaOrchestrator.class);
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(PropertyPlaceholderAutoConfiguration.class,
                    SslAutoConfiguration.class, RabbitAutoConfiguration.class))
            .withPropertyValues("spring.rabbitmq.addresses=127.0.0.1:" + System.getenv("SIDIS_TEST_RABBIT_PORT"),
                    "spring.rabbitmq.username=guest", "spring.rabbitmq.password=guest", "spring.rabbitmq.virtual-host=/")
            .withBean(FlightReadRepository.class, () -> flights)
            .withBean(SfoSagaOrchestrator.class, () -> orchestrator)
            .withUserConfiguration(Messaging.class);

    @Test
    void exhaustedSagaReplyIsRejectedOnceAfterThreeAttempts() {
        doThrow(new IllegalStateException("Database unavailable")).when(orchestrator).handleReply(any());
        runner.run(context -> {
            var rabbit = context.getBean(RabbitTemplate.class);
            var reply = SagaMessage.of(UUID.randomUUID(), 42L, SagaMessageType.ROUTE_VALIDATED, "test", Map.of());
            var message = rabbit.getMessageConverter().toMessage(reply, new MessageProperties());
            message.getMessageProperties().setHeader("__TypeId__", "com.sidis.routeservice.Saga.SagaMessage");
            rabbit.send(REPLIES_EXCHANGE, reply.type().routingKey(), message);

            assertDeadLetter(rabbit, REPLY_QUEUE, message);
            verify(orchestrator, times(3)).handleReply(argThat(received -> reply.messageId().equals(received.messageId())));
        });
    }

    @Test
    void explicitRejectionBypassesRetries() {
        doThrow(new AmqpRejectAndDontRequeueException("Invalid envelope")).when(orchestrator).handleReply(any());
        runner.run(context -> {
            var rabbit = context.getBean(RabbitTemplate.class);
            var reply = SagaMessage.of(UUID.randomUUID(), 42L, SagaMessageType.SLOT_RESERVED, "test", Map.of());
            var message = rabbit.getMessageConverter().toMessage(reply, new MessageProperties());
            rabbit.send(REPLIES_EXCHANGE, reply.type().routingKey(), message);

            assertDeadLetter(rabbit, REPLY_QUEUE, message);
            verify(orchestrator).handleReply(any());
        });
    }

    @Test
    void rejectedCommandsReachOnlyTheirOwnDeadLetterQueue() {
        var commands = Map.of(ROUTE_COMMAND_QUEUE, SagaMessageType.VALIDATE_ROUTE,
                AIRPORT_COMMAND_QUEUE, SagaMessageType.RELEASE_SLOT,
                AIRCRAFT_COMMAND_QUEUE, SagaMessageType.RESERVE_AIRCRAFT);
        runner.run(context -> {
            var rabbit = context.getBean(RabbitTemplate.class);
            commands.forEach((source, type) -> {
                var command = SagaMessage.of(UUID.randomUUID(), 42L, type, "test", Map.of());
                var message = rabbit.getMessageConverter().toMessage(command, new MessageProperties());
                // Stand in for a participant rejecting the command on this isolated broker.
                rabbit.execute(channel -> {
                    channel.basicPublish(COMMANDS_EXCHANGE, type.routingKey(), null, message.getBody());
                    var delivery = await().pollInSameThread().until(() -> channel.basicGet(source, false), Objects::nonNull);
                    channel.basicReject(delivery.getEnvelope().getDeliveryTag(), false);
                    return null;
                });
                assertDeadLetter(rabbit, source, message);
            });
        });
    }

    @Test
    void transientProjectionFailureRecoversWithoutDeadLetter() {
        when(flights.findById(42L)).thenThrow(new IllegalStateException("Redis unavailable")).thenReturn(Optional.empty());
        runner.run(context -> {
            var rabbit = context.getBean(RabbitTemplate.class);
            var event = new FlightReadModel(42L, null, null, null, null, null, null, null, 1L);
            rabbit.convertAndSend(FLIGHT_EXCHANGE, FLIGHT_UPDATED_KEY, event);

            verify(flights, timeout(10_000)).save(event);
            verify(flights, times(2)).findById(42L);
            assertNull(rabbit.receive(FLIGHT_SYNC_QUEUE + ".dlq", 500));
        });
    }

    @Test
    void malformedJsonIsDeadLetteredBeforeProjection() {
        runner.run(context -> {
            var rabbit = context.getBean(RabbitTemplate.class);
            var properties = new MessageProperties();
            properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            var message = new Message(new byte[]{'{'}, properties);
            rabbit.send(FLIGHT_EXCHANGE, FLIGHT_UPDATED_KEY, message);

            assertDeadLetter(rabbit, FLIGHT_SYNC_QUEUE, message);
            verifyNoInteractions(flights);
        });
    }

    private static void assertDeadLetter(RabbitTemplate rabbit, String source, Message original) {
        var rejected = rabbit.receive(source + ".dlq", 10_000);
        assertNotNull(rejected);
        assertArrayEquals(original.getBody(), rejected.getBody());
        var properties = rejected.getMessageProperties();
        assertEquals("sidis.dlx", properties.getReceivedExchange());
        assertEquals(source, properties.getReceivedRoutingKey());
        var death = properties.getXDeathHeader().getFirst();
        assertEquals(source, death.get("queue").toString());
        assertEquals("rejected", death.get("reason").toString());
        assertEquals(1L, death.get("count"));
    }
}

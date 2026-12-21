package com.sidis.aircraftservice.Saga;

import com.sidis.aircraftservice.Aircraft.infrastructure.EventStoreImpl;
import com.sidis.aircraftservice.infrastructure.messaging.AfterCommitRabbitMqPublisher;
import com.sidis.aircraftservice.infrastructure.messaging.PrincipalPropagation;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.Query;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.amqp.AmqpConnectException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static com.sidis.aircraftservice.Saga.SagaMessage.Type.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringJUnitConfig
class SfoAircraftPublicationTest {
    @Configuration
    @EnableTransactionManagement
    @Import({SfoAircraftListener.class, AfterCommitRabbitMqPublisher.class})
    static class Config {
        @Bean
        DataSourceTransactionManager transactionManager(DataSource dataSource) {
            return new DataSourceTransactionManager(dataSource);
        }

        @Bean
        Jackson2JsonMessageConverter messageConverter() {
            return new Jackson2JsonMessageConverter();
        }
    }

    @MockitoBean DataSource dataSource;
    @MockitoBean EntityManager entityManager;
    @MockitoBean EventStoreImpl aircraft;
    @MockitoBean RabbitTemplate rabbit;
    @Autowired SfoAircraftListener listener;
    @Autowired DataSourceTransactionManager transactionManager;
    @Autowired Jackson2JsonMessageConverter converter;

    private final Connection connection = mock(Connection.class);
    private final SagaMessage command = new SagaMessage(UUID.randomUUID(), UUID.randomUUID(), 1L,
            RESERVE_AIRCRAFT, 1, "planner", Instant.now(), Map.of("registrationNumber", "CS-TQA",
            "windowStart", "2027-01-02T10:00", "windowEnd", "2027-01-02T11:00"));
    private final SagaMessage reply = command.reply(AIRCRAFT_RESERVED);

    @BeforeEach
    void prepareRedelivery() throws SQLException {
        when(dataSource.getConnection()).thenReturn(connection);
        when(entityManager.createNativeQuery(anyString())).thenAnswer(invocation -> {
            assertEquals(command.sagaId().toString(), MDC.get("sagaId"));
            return mock(Query.class, RETURNS_SELF);
        });
        var receipt = new SfoAircraftReceipt();
        ReflectionTestUtils.setField(receipt, "flightId", command.flightId());
        receipt.process(command, () -> reply);
        when(entityManager.find(SfoAircraftReceipt.class, command.sagaId(), LockModeType.PESSIMISTIC_WRITE))
                .thenReturn(receipt);
    }

    @Test
    void publishesStoredReplyOnlyAfterCommitWithOriginalHeaders() throws SQLException {
        listener.onCommand(command);
        assertNull(MDC.get("sagaId"));

        var sent = ArgumentCaptor.forClass(Message.class);
        var order = inOrder(connection, rabbit);
        order.verify(connection).commit();
        order.verify(rabbit).convertAndSend(eq("sfo.replies"), eq("reply.aircraft.reserved"), sent.capture());
        var properties = sent.getValue().getMessageProperties();
        assertEquals(reply.messageId().toString(), properties.getMessageId());
        assertEquals(command.sagaId().toString(), properties.getCorrelationId());
        assertEquals("planner", PrincipalPropagation.principalOf(properties).orElseThrow());
        properties.setInferredArgumentType(SagaMessage.class);
        assertEquals(reply, converter.fromMessage(sent.getValue()));
        verifyNoInteractions(aircraft);
    }

    @Test
    void brokerFailureAfterCommitDoesNotReachListenerAndRetryReplaysReply() throws SQLException {
        doThrow(new AmqpConnectException(new java.net.ConnectException("broker unavailable"))).doNothing()
                .when(rabbit).convertAndSend(eq("sfo.replies"), eq("reply.aircraft.reserved"), any(Message.class));

        assertDoesNotThrow(() -> listener.onCommand(command));
        verify(connection).commit();
        listener.onCommand(new SagaMessage(UUID.randomUUID(), command.sagaId(), command.flightId(),
                RESERVE_AIRCRAFT, 1, command.principal(), Instant.now(), command.payload()));

        var sent = ArgumentCaptor.forClass(Message.class);
        verify(rabbit, times(2)).convertAndSend(eq("sfo.replies"), eq("reply.aircraft.reserved"), sent.capture());
        for (Message message : sent.getAllValues()) {
            assertEquals(reply.messageId().toString(), message.getMessageProperties().getMessageId());
        }
        verifyNoInteractions(aircraft);
    }

    @Test
    void rollbackDoesNotPublishReply() throws SQLException {
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            listener.onCommand(command);
            verifyNoInteractions(rabbit);
            status.setRollbackOnly();
        });

        verify(connection).rollback();
        verifyNoInteractions(rabbit);
    }
}

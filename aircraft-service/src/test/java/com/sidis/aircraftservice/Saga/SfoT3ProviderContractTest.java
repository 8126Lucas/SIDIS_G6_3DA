package com.sidis.aircraftservice.Saga;

import com.sidis.aircraftservice.Aircraft.domain.Aircraft;
import com.sidis.aircraftservice.Aircraft.domain.AircraftEvent;
import com.sidis.aircraftservice.Aircraft.infrastructure.EventStoreImpl;
import com.sidis.aircraftservice.contract.Contracts;
import com.sidis.aircraftservice.infrastructure.messaging.AfterCommitRabbitMqPublisher;
import com.sidis.aircraftservice.infrastructure.messaging.RabbitMQConfig;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.TypedQuery;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class SfoT3ProviderContractTest {
    //O ->> aircraft
    private final MessageConverter converter = new RabbitMQConfig().jsonMessageConverter();

    @Test
    void acceptsTheContractCommand() throws Exception {
        var reply = handle();
        assertEquals("AIRCRAFT_RESERVED", reply.get("type").asText());
    }

    @SuppressWarnings("unchecked")
    private com.fasterxml.jackson.databind.JsonNode handle() throws Exception {
        var properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setInferredArgumentType(SagaMessage.class);
        var command = (SagaMessage) converter.fromMessage(
                new Message(Contracts.bytes("sfo-t3/examples/command.json"), properties));

        EntityManager entityManager = mock(EntityManager.class, RETURNS_DEEP_STUBS);
        var receipt = new SfoAircraftReceipt();
        ReflectionTestUtils.setField(receipt, "sagaId", command.sagaId());
        ReflectionTestUtils.setField(receipt, "flightId", command.flightId());
        doReturn(receipt).when(entityManager)
                .find(SfoAircraftReceipt.class, command.sagaId(), LockModeType.PESSIMISTIC_WRITE);

        TypedQuery<AircraftEvent> events = mock(TypedQuery.class, RETURNS_SELF);
        doReturn(List.of(mock(AircraftEvent.class))).when(events).getResultList();
        doReturn(events).when(entityManager).createQuery(anyString(), eq(AircraftEvent.class));
        TypedQuery<Long> count = mock(TypedQuery.class, RETURNS_SELF);
        doReturn(0L).when(count).getSingleResult();
        doReturn(count).when(entityManager).createQuery(anyString(), eq(Long.class));

        EventStoreImpl store = mock(EventStoreImpl.class);
        Aircraft aircraft = mock(Aircraft.class);
        lenient().when(aircraft.isReadyForFlight()).thenReturn(true);
        lenient().when(store.load("CS-TQA")).thenReturn(aircraft);

        ApplicationEventPublisher publisher = mock(ApplicationEventPublisher.class);
        new SfoAircraftListener(entityManager, publisher, converter, store).onCommand(command);

        ArgumentCaptor<Object> published = ArgumentCaptor.forClass(Object.class);
        verify(publisher).publishEvent(published.capture());
        var pending = (AfterCommitRabbitMqPublisher.PendingMessage) published.getValue();
        var body = Contracts.json(((Message) pending.payload()).getBody());

        Contracts.assertMatches("sfo-t3/reply.schema.json", body);
        assertEquals("sfo.replies", pending.exchange());
        assertEquals(command.sagaId(), UUID.fromString(body.get("sagaId").asText()));
        assertEquals(command.flightId(), body.get("flightId").asLong());
        return body;
    }
}

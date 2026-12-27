package com.sidis.aircraftservice.Saga;

import au.com.dius.pact.provider.junitsupport.loader.PactFolder;
import au.com.dius.pact.provider.PactVerifyProvider;
import au.com.dius.pact.provider.junit5.MessageTestTarget;
import au.com.dius.pact.provider.junit5.PactVerificationContext;
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider;
import au.com.dius.pact.provider.junitsupport.Provider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import com.sidis.aircraftservice.Aircraft.domain.Aircraft;
import com.sidis.aircraftservice.Aircraft.domain.AircraftEvent;
import com.sidis.aircraftservice.Aircraft.infrastructure.EventStoreImpl;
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

/** Verifica que as respostas do listener real cumprem o pacto do orquestrador. */
@Provider("aircraft-service")
@PactFolder("../contracts/pacts")
public class SfoRepliesProviderPactTest {

    private final MessageConverter converter = new RabbitMQConfig().jsonMessageConverter();

    @BeforeEach
    void target(PactVerificationContext context) {
        context.setTarget(new MessageTestTarget(List.of("com.sidis.aircraftservice.Saga")));
    }

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider.class)
    void verifyPact(PactVerificationContext context) {
        context.verifyInteraction();
    }

    @PactVerifyProvider("aircraft reserved reply")
    public String reserved() {
        return handle(true, 0L);
    }

    @PactVerifyProvider("aircraft unavailable reply")
    public String unavailable() {
        return handle(false, 0L);
    }

    @PactVerifyProvider("aircraft turnaround reply")
    public String turnaround() {
        return handle(true, 1L);
    }

    @SuppressWarnings("unchecked")
    private String handle(boolean ready, long conflicts) {
        var command = new SagaMessage(UUID.randomUUID(), UUID.randomUUID(), 1L,
                SagaMessage.Type.RESERVE_AIRCRAFT, 1, "planner", Instant.now(),
                Map.of("registrationNumber", "CS-TQA",
                        "windowStart", "2027-01-02T10:00", "windowEnd", "2027-01-02T11:00"));

        EntityManager entityManager = mock(EntityManager.class, RETURNS_DEEP_STUBS);
        var receipt = new SfoAircraftReceipt();
        ReflectionTestUtils.setField(receipt, "sagaId", command.sagaId());
        ReflectionTestUtils.setField(receipt, "flightId", command.flightId());
        doReturn(receipt).when(entityManager)
                .find(SfoAircraftReceipt.class, command.sagaId(), LockModeType.PESSIMISTIC_WRITE);

        TypedQuery<AircraftEvent> events = mock(TypedQuery.class, RETURNS_SELF);
        doReturn(ready ? List.of(mock(AircraftEvent.class)) : List.of()).when(events).getResultList();
        doReturn(events).when(entityManager).createQuery(anyString(), eq(AircraftEvent.class));
        TypedQuery<Long> count = mock(TypedQuery.class, RETURNS_SELF);
        doReturn(conflicts).when(count).getSingleResult();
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
        return new String(((Message) pending.payload()).getBody(), StandardCharsets.UTF_8);
    }
}

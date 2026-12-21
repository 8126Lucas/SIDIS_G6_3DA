package com.sidis.routeservice.Saga;

import com.sidis.routeservice.Route.domain.Route;
import com.sidis.routeservice.Route.infrastructure.RouteRepository;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.sidis.routeservice.Saga.SagaMessage.Type.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = {
        "spring.config.name=sfo-test",
        "spring.datasource.url=jdbc:h2:mem:route;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "spring.jpa.hibernate.ddl-auto=create-drop"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(SfoRouteListener.class)
class SfoRouteListenerTest {
    @MockitoBean RabbitTemplate rabbit;
    @Autowired SfoRouteListener listener;

    @MockitoBean RouteRepository routes;

    @Test
    void rejectsMalformedCommandsWithoutRequeue() {
        assertThrows(AmqpRejectAndDontRequeueException.class, () -> listener.onCommand(null));
        assertInvalid(null);
        assertInvalid(Map.of());
        assertInvalid(Map.of("routeId", "abc"));
        assertInvalid(Map.of("routeId", 1.5));
        assertInvalid(Map.of("routeId", "9223372036854775808"));
        verifyNoInteractions(routes, rabbit);
    }

    private void assertInvalid(Map<String, Object> payload) {
        var command = new SagaMessage(UUID.randomUUID(), UUID.randomUUID(), 1L, VALIDATE_ROUTE, 1,
                "planner", Instant.now(), payload);
        assertThrows(AmqpRejectAndDontRequeueException.class, () -> listener.onCommand(command));
        assertNull(MDC.get("sagaId"));
    }

    @Test
    void concurrentDeliveriesCommitOneDecision() throws Exception {
        UUID sagaId = UUID.randomUUID();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> {
                start.await();
                listener.onCommand(validate(sagaId));
                return null;
            });
            var second = pool.submit(() -> {
                start.await();
                listener.onCommand(validate(sagaId));
                return null;
            });
            start.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        }

        verify(routes).findById(10L);
        var replies = ArgumentCaptor.forClass(SagaMessage.class);
        verify(rabbit, times(2)).convertAndSend(eq("sfo.replies"), eq("reply.route.rejected"),
                replies.capture(), any(MessagePostProcessor.class));
        assertEquals(1, replies.getAllValues().stream().distinct().count());
    }

    @Test
    void failedValidationRollsBackReceipt() {
        var command = validate(UUID.randomUUID());
        when(routes.findById(10L)).thenAnswer(invocation -> {
            assertEquals(command.sagaId().toString(), MDC.get("sagaId"));
            throw new IllegalStateException("read failed");
        }).thenReturn(Optional.empty());
        assertThrows(IllegalStateException.class, () -> listener.onCommand(command));
        assertNull(MDC.get("sagaId"));
        verifyNoInteractions(rabbit);
        listener.onCommand(command);
        verify(routes, times(2)).findById(10L);
        verify(rabbit).convertAndSend(eq("sfo.replies"), eq("reply.route.rejected"),
                any(SagaMessage.class), any(MessagePostProcessor.class));
    }

    @Test
    void lostReplyDoesNotRepeatValidation() {
        SagaMessage command = new SagaMessage(UUID.randomUUID(), UUID.randomUUID(), 1L, VALIDATE_ROUTE,
                1, "planner", Instant.now(), Map.of("routeId", 55));
        doThrow(new IllegalStateException("broker unavailable")).doNothing()
                .when(rabbit).convertAndSend(anyString(), anyString(), any(SagaMessage.class), any(MessagePostProcessor.class));

        assertThrows(IllegalStateException.class, () -> listener.onCommand(command));
        listener.onCommand(command);

        verify(routes).findById(55L);
        var replies = ArgumentCaptor.forClass(SagaMessage.class);
        verify(rabbit, times(2)).convertAndSend(eq("sfo.replies"), eq("reply.route.rejected"),
                replies.capture(), any(MessagePostProcessor.class));
        assertEquals(1, replies.getAllValues().stream().distinct().count());
    }

    @Test
    void replayDoesNotValidateTheRouteAgain() {
        Route route = mock(Route.class);
        when(route.isOperational()).thenReturn(true);
        when(routes.findById(10L)).thenReturn(Optional.of(route));
        UUID sagaId = UUID.randomUUID();
        SagaMessage command = validate(sagaId);
        listener.onCommand(command);
        listener.onCommand(command);
        listener.onCommand(validate(sagaId));

        verify(routes, times(1)).findById(10L);
        verify(rabbit, times(3)).convertAndSend(eq("sfo.replies"), eq("reply.route.validated"),
                any(SagaMessage.class), any(MessagePostProcessor.class));
    }

    private SagaMessage validate(UUID sagaId) {
        return new SagaMessage(UUID.randomUUID(), sagaId, 1L, VALIDATE_ROUTE, 1,
                "planner", Instant.now(), Map.of("routeId", 10));
    }
}

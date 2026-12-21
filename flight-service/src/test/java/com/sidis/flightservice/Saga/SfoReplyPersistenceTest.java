package com.sidis.flightservice.Saga;

import com.sidis.flightservice.Saga.domain.SfoSagaInstance;
import com.sidis.flightservice.Saga.domain.SagaMessage;
import jakarta.persistence.EntityManager;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Map;

import static com.sidis.flightservice.Saga.domain.SagaMessageType.*;
import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest(showSql = false, properties = {"spring.config.name=sfo-test", "spring.jpa.hibernate.ddl-auto=create-drop"})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class SfoReplyPersistenceTest {
    @Autowired EntityManager entityManager;
    @Autowired TransactionTemplate transactions;

    @Test
    void databaseRejectsDuplicateReplyForSameSaga() {
        var departure = LocalDateTime.of(2027, 1, 2, 10, 0);
        var saga = SfoSagaInstance.start(1L, 10L, "OPO", "LIS", "CS-TQA", "A320",
                departure, departure.plusHours(1), "planner");
        var reply = SagaMessage.of(saga.getSagaId(), 1L, ROUTE_VALIDATED, "planner", Map.of());
        assertTrue(saga.acceptReply(reply));
        transactions.executeWithoutResult(status -> entityManager.persist(saga));

        assertThrows(ConstraintViolationException.class, () -> transactions.executeWithoutResult(status ->
                entityManager.createNativeQuery("insert into sfo_processed_replies (saga_id, message_id) values (?1, ?2)")
                        .setParameter(1, saga.getSagaId()).setParameter(2, reply.messageId()).executeUpdate()));
    }

    @Test
    void replyIdAndTransitionCommitOrRollBackTogether() {
        var departure = LocalDateTime.of(2027, 1, 2, 10, 0);
        var saga = SfoSagaInstance.start(1L, 10L, "OPO", "LIS", "CS-TQA", "A320",
                departure, departure.plusHours(1), "planner");
        transactions.executeWithoutResult(status -> entityManager.persist(saga));
        var reply = SagaMessage.of(saga.getSagaId(), 1L, ROUTE_VALIDATED, "planner", Map.of());

        transactions.executeWithoutResult(status -> {
            var current = entityManager.find(SfoSagaInstance.class, saga.getSagaId());
            assertTrue(current.acceptReply(reply));
            current.routeValidated();
            entityManager.flush();
            status.setRollbackOnly();
        });
        transactions.executeWithoutResult(status -> {
            var current = entityManager.find(SfoSagaInstance.class, saga.getSagaId());
            assertTrue(current.acceptReply(reply));
            current.routeValidated();
        });
        transactions.executeWithoutResult(status -> {
            var current = entityManager.find(SfoSagaInstance.class, saga.getSagaId());
            assertFalse(current.acceptReply(reply));
            assertFalse(current.acceptReply(new SagaMessage(reply.messageId(), saga.getSagaId(), 1L,
                    SLOT_RESERVED, 1, "planner", reply.occurredAt(), Map.of())));
            assertTrue(current.acceptReply(SagaMessage.of(saga.getSagaId(), 1L, SLOT_RESERVED, "planner", Map.of())));
            current.slotReserved();
        });
    }
}

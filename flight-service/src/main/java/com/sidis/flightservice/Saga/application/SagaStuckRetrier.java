package com.sidis.flightservice.Saga.application;

import com.sidis.flightservice.Saga.domain.SagaState;
import com.sidis.flightservice.Saga.domain.SfoSagaInstance;
import com.sidis.flightservice.Saga.infrastructure.SfoSagaRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

/**
 * Finds Sagas that have been waiting for a reply for too long (lost command, lost reply, participant or
 * broker down, orchestrator replica restarted) and resends the pending command or gives up.
 * This is what allows a restarted replica to resume or compensate a Saga.
 *
 * <p>Several replicas may run this job at the same time: duplicate commands are harmless because
 * participants are idempotent by sagaId, and optimistic-lock conflicts on the Saga row are ignored.</p>
 */
@Component
public class SagaStuckRetrier {

    private static final Logger log = LoggerFactory.getLogger(SagaStuckRetrier.class);

    private final SfoSagaRepository sagaRepository;
    private final SfoSagaOrchestrator orchestrator;
    private final Duration resendAfter;
    private final int maxAttempts;

    public SagaStuckRetrier(SfoSagaRepository sagaRepository,
                            SfoSagaOrchestrator orchestrator,
                            @Value("${saga.sfo.resend-after:PT30S}") Duration resendAfter,
                            @Value("${saga.sfo.max-attempts:5}") int maxAttempts) {
        this.sagaRepository = sagaRepository;
        this.orchestrator = orchestrator;
        this.resendAfter = resendAfter;
        this.maxAttempts = maxAttempts;
    }

    @Scheduled(fixedDelayString = "${saga.sfo.check-interval:PT10S}")
    public void retryStuckSagas() {
        Instant threshold = Instant.now().minus(resendAfter);
        for (SfoSagaInstance saga : sagaRepository.findByStateInAndLastCommandAtBefore(SagaState.ACTIVE, threshold)) {
            try {
                if (saga.getAttempts() >= maxAttempts) {
                    orchestrator.giveUp(saga.getSagaId());
                } else {
                    orchestrator.resendCurrentCommand(saga.getSagaId());
                }
            } catch (OptimisticLockingFailureException e) {
                log.debug("Saga {} changed by another replica, skipping", saga.getSagaId());
            }
        }
    }
}

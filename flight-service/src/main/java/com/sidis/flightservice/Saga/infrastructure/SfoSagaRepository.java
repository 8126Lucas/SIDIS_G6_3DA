package com.sidis.flightservice.Saga.infrastructure;

import com.sidis.flightservice.Saga.domain.SagaState;
import com.sidis.flightservice.Saga.domain.SfoSagaInstance;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface SfoSagaRepository extends JpaRepository<SfoSagaInstance, UUID> {

    /** Sagas still waiting for a reply whose last command was sent before {@code before}. */
    List<SfoSagaInstance> findByStateInAndLastCommandAtBefore(Collection<SagaState> states, Instant before);
}

package com.sidis.aircraftservice.Aircraft.infrastructure;

import com.sidis.aircraftservice.Aircraft.domain.AircraftEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Repository
public interface AircraftEventJpaRepository extends JpaRepository<AircraftEvent, UUID> {
    List<AircraftEvent> findByAggregateIdOrderByVersionAsc(String aggregateId);
    List<AircraftEvent> findAllByOrderByAggregateIdAscVersionAsc();
    List<AircraftEvent> findByAggregateIdAndVersionGreaterThanOrderByVersionAsc(String aggregateId, Integer version);
    List<AircraftEvent> findByAggregateIdAndCreatedAtLessThanEqualOrderByVersionAsc(String aggregateId, LocalDateTime at);
    List<AircraftEvent> findByAggregateIdAndVersionGreaterThanAndCreatedAtLessThanEqualOrderByVersionAsc(String aggregateId, Integer version, LocalDateTime at);
}
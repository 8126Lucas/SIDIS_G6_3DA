package com.sidis.aircraftservice.Aircraft.infrastructure;

import com.sidis.aircraftservice.Aircraft.domain.AircraftSnapshot;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface AircraftSnapshotJpaRepository extends JpaRepository<AircraftSnapshot, UUID> {
    Optional<AircraftSnapshot> findTopByAggregateIdOrderByVersionDesc(String aggregateId);
    Optional<AircraftSnapshot> findTopByAggregateIdAndCreatedAtLessThanEqualOrderByVersionDesc(String aggregateId, LocalDateTime at);
}

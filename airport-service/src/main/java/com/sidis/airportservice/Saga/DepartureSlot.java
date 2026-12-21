package com.sidis.airportservice.Saga;

import jakarta.persistence.*;

import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "sfo_departure_slots", uniqueConstraints = @UniqueConstraint(columnNames = {"origin", "departure"}))
public class DepartureSlot {
    @Id
    private UUID sagaId;
    @Column(nullable = false, length = 3)
    private String origin;
    @Column(nullable = false)
    private LocalDateTime departure;

    protected DepartureSlot() {
    }

    public DepartureSlot(UUID sagaId, String origin, LocalDateTime departure) {
        this.sagaId = sagaId;
        this.origin = origin;
        this.departure = departure;
    }
}

package com.sidis.aircraftservice.Saga;

import jakarta.persistence.*;

import java.time.LocalDateTime;
import java.util.UUID;

@Entity
@Table(name = "sfo_aircraft_bookings", indexes = @Index(columnList = "registration"))
public class AircraftBooking {
    @Id
    private UUID sagaId;
    @Column(nullable = false)
    private String registration;
    @Column(nullable = false)
    private LocalDateTime windowStart;
    @Column(nullable = false)
    private LocalDateTime windowEnd;

    protected AircraftBooking() {
    }

    public AircraftBooking(UUID sagaId, String registration, LocalDateTime windowStart, LocalDateTime windowEnd) {
        this.sagaId = sagaId;
        this.registration = registration;
        this.windowStart = windowStart;
        this.windowEnd = windowEnd;
    }
}

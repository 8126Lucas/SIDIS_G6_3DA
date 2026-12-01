package com.sidis.aircraftservice.Aircraft.domain;


import java.time.LocalDate;
import java.util.UUID;

public class AircraftCertification {
    private Long aircraftCertificationId;
    private String name;
    private String category;
    private LocalDate startAt;
    private LocalDate expiresAt;

    protected AircraftCertification() {}

    public AircraftCertification(
            String name,
            String category,
            LocalDate startAt,
            LocalDate expiresAt
    ) {
        this.name = name;
        this.category = category;
        this.startAt = startAt;
        this.expiresAt = expiresAt;
    }

    public boolean isValid() {
        return !LocalDate.now().isAfter(expiresAt);
    }
}
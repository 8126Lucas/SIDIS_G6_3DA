package com.sidis.aircraftservice.Aircraft.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.time.LocalDate;

@JsonIgnoreProperties(ignoreUnknown = true)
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

    public Long getAircraftCertificationId() {
        return aircraftCertificationId;
    }

    public void setAircraftCertificationId(Long aircraftCertificationId) {
        this.aircraftCertificationId = aircraftCertificationId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getCategory() {
        return category;
    }

    public void setCategory(String category) {
        this.category = category;
    }

    public LocalDate getStartAt() {
        return startAt;
    }

    public void setStartAt(LocalDate startAt) {
        this.startAt = startAt;
    }

    public LocalDate getExpiresAt() {
        return expiresAt;
    }

    public void setExpiresAt(LocalDate expiresAt) {
        this.expiresAt = expiresAt;
    }

    @JsonIgnore
    public boolean isValid() {
        return expiresAt != null && !LocalDate.now().isAfter(expiresAt);
    }
}
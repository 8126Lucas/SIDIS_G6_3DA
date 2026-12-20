package com.sidis.aircraftservice.Aircraft.domain;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

public class SeatingPack {
    private Integer seatingCapacity;
    private String seatingOrientation;

    protected SeatingPack() {}

    @JsonCreator
    public SeatingPack(
            @JsonProperty("seatingCapacity") Integer seatingCapacity,
            @JsonProperty("seatingOrientation") String seatingOrientation
    ) {
        this.seatingCapacity = seatingCapacity;
        this.seatingOrientation = seatingOrientation;
    }

    public Integer getSeatingCapacity() {
        return seatingCapacity;
    }

    public String getSeatingOrientation() {
        return seatingOrientation;
    }
}
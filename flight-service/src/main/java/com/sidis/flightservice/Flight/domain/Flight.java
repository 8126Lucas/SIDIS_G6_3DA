package com.sidis.flightservice.Flight.domain;

import jakarta.persistence.*;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;

@Entity
@Table(name = "company_flights")
public class Flight {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long flightId;

    @Version
    private Long version;

    @Embedded
    private RouteReference routeId;

    @Embedded
    @AttributeOverride(
            name = "registrationNumber",
            column = @Column(name = "aircraft_registration", nullable = false)
    )
    private AircraftReference aircraftRegistrationNumber;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private FlightStatus flightStatus;

    @Column(nullable = false)
    private LocalDateTime scheduledDeparture;

    @Column(nullable = false)
    private LocalDateTime scheduledArrival;

    @Column
    private LocalDateTime timeOfDeparture;

    @Column
    private LocalDateTime timeOfArrival;

    protected Flight() {
    }

    public Flight(RouteReference route, AircraftReference aircraft, LocalDateTime scheduledDeparture,
            LocalDateTime scheduledArrival) {
        this.flightStatus=FlightStatus.SCHEDULED;
        this.routeId = route;
        this.aircraftRegistrationNumber = aircraft;
        this.scheduledDeparture = scheduledDeparture;
        this.scheduledArrival = scheduledArrival;
    }

    /** T1 of the SFO Saga: the flight exists but is not confirmed yet (semantic lock). */
    public static Flight pending(RouteReference route, AircraftReference aircraft,
                                 LocalDateTime scheduledDeparture, LocalDateTime scheduledArrival) {
        Flight flight = new Flight(route, aircraft, scheduledDeparture, scheduledArrival);
        flight.flightStatus = FlightStatus.PENDING;
        return flight;
    }

    /** T4 of the SFO Saga. Idempotent: confirming an already scheduled flight does nothing. */
    public void confirmScheduled() {
        if (flightStatus == FlightStatus.SCHEDULED) return;
        if (flightStatus != FlightStatus.PENDING) {
            throw new IllegalStateException("Only a PENDING flight can be scheduled, current: " + flightStatus);
        }
        this.flightStatus = FlightStatus.SCHEDULED;
    }

    /** Compensation of T1 (SFO Saga). The flight is kept for audit, only its status changes. Idempotent. */
    public void reject() {
        if (flightStatus == FlightStatus.REJECTED) return;
        if (flightStatus != FlightStatus.PENDING) {
            throw new IllegalStateException("Only a PENDING flight can be rejected, current: " + flightStatus);
        }
        this.flightStatus = FlightStatus.REJECTED;
    }

    public void updateAircraft(AircraftReference aircraft) {
        if (aircraft == null) {
            throw new IllegalArgumentException(
                    "Aircraft cannot be null"
            );
        }
        if (this.flightStatus == FlightStatus.ARRIVED) {
            throw new IllegalStateException(
                    "Cannot change aircraft of completed flight"
            );
        }
        this.aircraftRegistrationNumber = aircraft;
    }

    public void changeRoute(RouteReference route) {
        if (route == null) {
            throw new IllegalArgumentException(
                    "Route cannot be null"
            );
        }
        if (this.flightStatus == FlightStatus.ARRIVED) {
            throw new IllegalStateException(
                    "Cannot change route of completed flight"
            );
        }
        this.routeId = route;
    }

    public void startFlight() {
        if (flightStatus != FlightStatus.SCHEDULED) {
            throw new IllegalStateException(
                    "Flight cannot be started"
            );
        }
        this.flightStatus = FlightStatus.IN_PROGRESS;
        this.timeOfDeparture = LocalDateTime.now();
    }

    public void completeFlight() {
        if (this.flightStatus != FlightStatus.IN_PROGRESS) {
            throw new IllegalStateException(
                    "Flight is not in progress"
            );
        }
        this.flightStatus = FlightStatus.ARRIVED;
        this.timeOfArrival = LocalDateTime.now();
        Double hours=getFlightHours();
        //this.aircraft.updateOperationalHours(hours);
        //this.aircraft.updateFlightHours(hours);
        //this.aircraft.updateMeanRange(this.route.getDistanceKm());
    }

    public void cancelFlight() {
        if (flightStatus == FlightStatus.ARRIVED) {
            throw new IllegalStateException(
                    "Completed flight cannot be cancelled"
            );
        }
        this.flightStatus = FlightStatus.CANCELED;
    }

    public boolean isActive() {
        return flightStatus == FlightStatus.IN_PROGRESS;
    }

    public Long getFlightId() {
        return flightId;
    }

    public Long getVersion() {
        return version;
    }

    public RouteReference getRoute() {
        return routeId;
    }

    public AircraftReference getAircraft() {
        return aircraftRegistrationNumber;
    }

    public FlightStatus getFlightStatus() {
        return flightStatus;
    }

    public LocalDateTime getScheduledDeparture() {
        return scheduledDeparture;
    }

    public LocalDateTime getScheduledArrival() {
        return scheduledArrival;
    }

    public LocalDateTime getTimeOfDeparture() {
        return timeOfDeparture;
    }

    public LocalDateTime getTimeOfArrival() {
        return timeOfArrival;
    }

    public Double getFlightHours() {
        if(this.flightStatus == FlightStatus.ARRIVED) {
            Long minutes=ChronoUnit.MINUTES.between(this.timeOfDeparture, this.timeOfArrival);
            if(minutes<10){
                return ChronoUnit.MINUTES.between(this.scheduledDeparture, this.scheduledArrival)/60.0;
            }
            return minutes/60.0;
        }
        return null;
    }
}

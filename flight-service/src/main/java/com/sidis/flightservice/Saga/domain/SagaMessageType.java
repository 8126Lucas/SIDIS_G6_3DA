package com.sidis.flightservice.Saga.domain;

/**
 * Commands (orchestrator → participants) and replies (participants → orchestrator) of the SFO Saga.
 * The routing key is the contract used in RabbitMQ.
 */
public enum SagaMessageType {
    // ---- commands ----
    VALIDATE_ROUTE("route.validate"),            // T2a  route-service
    RESERVE_SLOT("airport.reserve-slot"),        // T2b  airport-service (also applies the R0 curfew rule)
    RELEASE_SLOT("airport.release-slot"),        // compensation of T2b
    RESERVE_AIRCRAFT("aircraft.reserve"),        // T3   aircraft-service (pivot)

    // ---- replies ----
    ROUTE_VALIDATED("reply.route.validated"),
    ROUTE_REJECTED("reply.route.rejected"),
    SLOT_RESERVED("reply.airport.slot-reserved"),
    SLOT_REJECTED("reply.airport.slot-rejected"),
    SLOT_RELEASED("reply.airport.slot-released"),
    AIRCRAFT_RESERVED("reply.aircraft.reserved"),
    AIRCRAFT_REJECTED("reply.aircraft.rejected");

    private final String routingKey;

    SagaMessageType(String routingKey) {
        this.routingKey = routingKey;
    }

    public String routingKey() {
        return routingKey;
    }
}

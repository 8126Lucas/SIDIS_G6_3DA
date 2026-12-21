package com.sidis.flightservice.Saga.domain;

import jakarta.persistence.*;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Persisted state of one SFO Saga instance (table {@code sfo_saga}, in the flight database shared by all
 * flight-service replicas). Because the state is in the database, any replica can process the next reply
 * and a replica that restarts can resume or compensate the Saga.
 *
 * <p>{@code @Version} gives optimistic locking: if two replicas handle replies for the same Saga at the
 * same time, only one commit succeeds and the other message is redelivered.</p>
 */
@Entity
@Table(name = "sfo_saga", indexes = @Index(name = "idx_sfo_saga_state", columnList = "state"))
public class SfoSagaInstance {

    @Id
    private UUID sagaId;

    @Version
    private Long version;

    @Column(nullable = false)
    private Long flightId;

    @ElementCollection
    @CollectionTable(name = "sfo_processed_replies", joinColumns = @JoinColumn(name = "saga_id"),
            uniqueConstraints = @UniqueConstraint(columnNames = {"saga_id", "message_id"}))
    @Column(name = "message_id", nullable = false)
    private Set<UUID> processedReplies = new HashSet<>();

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 40)
    private SagaState state;

    @Column(nullable = false)
    private Long routeId;

    @Column(nullable = false, length = 3)
    private String originIata;

    @Column(nullable = false, length = 3)
    private String destinationIata;

    @Column(nullable = false, length = 10)
    private String aircraftRegistration;

    @Column(nullable = false)
    private String aircraftModelName;

    @Column(nullable = false)
    private LocalDateTime windowStart;

    @Column(nullable = false)
    private LocalDateTime windowEnd;

    private String failureReason;

    private String principal;

    /** How many times the command of the current step was sent (used by the stuck-saga retrier). */
    private int attempts;

    private Instant lastCommandAt;

    @Column(nullable = false)
    private Instant createdAt;

    private Instant updatedAt;

    protected SfoSagaInstance() {
    }

    public static SfoSagaInstance start(Long flightId, Long routeId, String originIata, String destinationIata,
                                        String aircraftRegistration, String aircraftModelName,
                                        LocalDateTime windowStart, LocalDateTime windowEnd, String principal) {
        SfoSagaInstance saga = new SfoSagaInstance();
        saga.sagaId = UUID.randomUUID();
        saga.flightId = flightId;
        saga.routeId = routeId;
        saga.originIata = originIata;
        saga.destinationIata = destinationIata;
        saga.aircraftRegistration = aircraftRegistration;
        saga.aircraftModelName = aircraftModelName;
        saga.windowStart = windowStart;
        saga.windowEnd = windowEnd;
        saga.principal = principal;
        saga.state = SagaState.AWAITING_ROUTE_VALIDATION; // T1 already done in the same transaction
        saga.createdAt = Instant.now();
        saga.updatedAt = saga.createdAt;
        return saga;
    }

    /** A reply is recorded in the same transaction as the state transition. */
    public boolean acceptReply(SagaMessage reply) {
        return reply.messageId() != null && sagaId.equals(reply.sagaId()) && flightId.equals(reply.flightId())
                && reply.schemaVersion() == SagaMessage.CURRENT_SCHEMA_VERSION
                && expects(reply.type()) && processedReplies.add(reply.messageId());
    }

    public boolean expects(SagaMessageType reply) {
        return switch (state) {
            case AWAITING_ROUTE_VALIDATION ->
                    reply == SagaMessageType.ROUTE_VALIDATED || reply == SagaMessageType.ROUTE_REJECTED;
            case AWAITING_SLOT ->
                    reply == SagaMessageType.SLOT_RESERVED || reply == SagaMessageType.SLOT_REJECTED;
            case AWAITING_AIRCRAFT ->
                    reply == SagaMessageType.AIRCRAFT_RESERVED || reply == SagaMessageType.AIRCRAFT_REJECTED;
            case COMPENSATING_SLOT -> reply == SagaMessageType.SLOT_RELEASED;
            case COMPLETED, REJECTED -> false;
        };
    }

    // ---------------- transitions ----------------

    public void routeValidated() {
        moveTo(SagaState.AWAITING_ROUTE_VALIDATION, SagaState.AWAITING_SLOT);
    }

    public void slotReserved() {
        moveTo(SagaState.AWAITING_SLOT, SagaState.AWAITING_AIRCRAFT);
    }

    /** T3 succeeded (pivot) and T4 is executed in the same local transaction. */
    public void complete() {
        moveTo(SagaState.AWAITING_AIRCRAFT, SagaState.COMPLETED);
    }

    /** T3 failed after T2b reserved a slot: the slot must be released before rejecting the flight. */
    public void startSlotCompensation(String reason) {
        moveTo(SagaState.AWAITING_AIRCRAFT, SagaState.COMPENSATING_SLOT);
        this.failureReason = reason;
    }

    /** Final failure state; the flight (T1) is compensated by the orchestrator in the same transaction. */
    public void reject(String reason) {
        if (state.isTerminal()) {
            throw new IllegalStateException("Saga " + sagaId + " is already " + state);
        }
        if (this.failureReason == null) {
            this.failureReason = reason;
        }
        this.state = SagaState.REJECTED;
        touch();
    }

    public void commandSent() {
        this.attempts++;
        this.lastCommandAt = Instant.now();
        touch();
    }

    private void moveTo(SagaState expected, SagaState next) {
        if (state != expected) {
            throw new IllegalStateException(
                    "Saga " + sagaId + " is in " + state + ", expected " + expected + " to move to " + next);
        }
        this.state = next;
        this.attempts = 0;
        touch();
    }

    private void touch() {
        this.updatedAt = Instant.now();
    }

    // ---------------- getters ----------------

    public UUID getSagaId() { return sagaId; }
    public Long getVersion() { return version; }
    public Long getFlightId() { return flightId; }
    public SagaState getState() { return state; }
    public Long getRouteId() { return routeId; }
    public String getOriginIata() { return originIata; }
    public String getDestinationIata() { return destinationIata; }
    public String getAircraftRegistration() { return aircraftRegistration; }
    public String getAircraftModelName() { return aircraftModelName; }
    public LocalDateTime getWindowStart() { return windowStart; }
    public LocalDateTime getWindowEnd() { return windowEnd; }
    public String getFailureReason() { return failureReason; }
    public String getPrincipal() { return principal; }
    public int getAttempts() { return attempts; }
    public Instant getLastCommandAt() { return lastCommandAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
}

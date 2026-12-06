package com.sidis.flightservice.Saga.api;

import com.sidis.flightservice.Saga.application.SfoSagaOrchestrator;
import com.sidis.flightservice.Saga.domain.SagaState;
import com.sidis.flightservice.Saga.domain.SfoSagaInstance;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import com.sidis.flightservice.infrastructure.messaging.PrincipalPropagation;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * v3 entry point of the SFO Saga. Because the Saga is asynchronous, creating a flight answers
 * 202 Accepted with the location of the Saga status; the client polls it until COMPLETED or COMPENSATION_REQUIRED.
 * The synchronous v2 endpoint (POST /api/flights/scheduled) stays available until WP5 deprecates it.
 */
@RestController
@RequestMapping("/api/v3/flights")
public class SfoSagaController {

    private final SfoSagaOrchestrator orchestrator;

    public SfoSagaController(SfoSagaOrchestrator orchestrator) {
        this.orchestrator = orchestrator;
    }

    @PostMapping
    @PreAuthorize("hasAnyRole('FLIGHT_PLANNER', 'ADMIN')")
    public ResponseEntity<SagaStatusResponse> scheduleFlight(@Valid @RequestBody ScheduleFlightV3Request request) {
        SfoSagaInstance saga = orchestrator.start(
                request.routeId(),
                request.aircraftRegistrationNumber(),
                request.scheduledDeparture(),
                request.scheduledArrival(),
                currentPrincipal());
        return ResponseEntity
                .accepted()
                .location(URI.create("/api/v3/flights/sagas/" + saga.getSagaId()))
                .body(SagaStatusResponse.from(saga));
    }

    @GetMapping("/sagas/{sagaId}")
    @PreAuthorize("hasAnyRole('FLIGHT_PLANNER', 'ADMIN', 'AUDITOR')")
    public SagaStatusResponse getSaga(@PathVariable UUID sagaId) {
        return SagaStatusResponse.from(orchestrator.find(sagaId));
    }

    private static String currentPrincipal() {
        return PrincipalPropagation.currentPrincipal().orElse("anonymous");
    }

    public record ScheduleFlightV3Request(
            @NotNull Long routeId,
            @NotBlank String aircraftRegistrationNumber,
            @NotNull LocalDateTime scheduledDeparture,
            @NotNull LocalDateTime scheduledArrival) {
    }

    public record SagaStatusResponse(
            UUID sagaId,
            Long flightId,
            SagaState state,
            String failureReason,
            Instant createdAt,
            Instant updatedAt) {

        public static SagaStatusResponse from(SfoSagaInstance saga) {
            return new SagaStatusResponse(saga.getSagaId(), saga.getFlightId(), saga.getState(),
                    saga.getFailureReason(), saga.getCreatedAt(), saga.getUpdatedAt());
        }
    }
}

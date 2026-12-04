package com.sidis.aircraftservice.Aircraft;

import com.sidis.aircraftservice.Aircraft.domain.Aircraft;
import com.sidis.aircraftservice.Aircraft.infrastructure.EventStoreImpl;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;

@RestController
@RequestMapping("/api/v3/aircraft")
@Tag(name = "Aircraft v3 (Time Travel)", description = "Temporal Queries and Event Sourcing state reconstruction")
public class HangarTemporalController {
    private final EventStoreImpl eventStore;

    public HangarTemporalController(EventStoreImpl eventStore) {
        this.eventStore = eventStore;
    }

    @GetMapping("/{id}/state")
    @Operation(summary = "Get Aircraft state at a specific point in time",
            description = "Reconstructs the aircraft state using snapshots and event replay up to the specified ISO-8601 timestamp.")
    @PreAuthorize("hasAnyRole('ADMIN', 'ATCC', 'BACKOFFICE', 'MAINTENANCE_SUPERVISOR', 'MAINTENANCE_TECHNICIAN','FLIGHT_PLANNER', 'MAINTENANCE_ENGINEER', 'AUDITOR')")
    public ResponseEntity<Aircraft> getAircraftStateAt(
            @PathVariable String id,
            @Parameter(description = "ISO-8601 timestamp (e.g. 2026-12-02T14:30:00)", required = true)
            @RequestParam("at") @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant at) {
        try {
            LocalDateTime createdAt = LocalDateTime.ofInstant(at, ZoneId.systemDefault());
            Aircraft aircraftState = eventStore.loadAt(id, createdAt);
            return ResponseEntity.ok(aircraftState);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.notFound().build();
        }
    }
}
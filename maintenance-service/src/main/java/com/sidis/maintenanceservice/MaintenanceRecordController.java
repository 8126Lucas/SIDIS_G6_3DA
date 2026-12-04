package com.sidis.maintenanceservice;

import com.sidis.maintenanceservice.application.*;
import com.sidis.maintenanceservice.domain.*;
import com.sidis.maintenanceservice.exceptions.DomainException;
import com.sidis.maintenanceservice.exceptions.ResourceNotFoundException;
import com.sidis.maintenanceservice.infrastructure.client.AircraftClientDTO;
import com.sidis.maintenanceservice.infrastructure.client.AircraftRestClientService;
import com.sidis.maintenanceservice.infrastructure.client.PeerForwarder;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("api/maintenance")
public class MaintenanceRecordController {

    private final AddMaintenanceTemplateUseCase addMaintenanceTemplateUseCase;
    private final AddMaintenanceRecordUseCase addMaintenanceRecordUseCase;
    private final AircraftRestClientService aircraftClient;
    private final MaintenanceTemplateSearchService maintenanceTemplateSearchService;
    private final MaintenanceRecordProgressService maintenanceRecordProgressService;
    private final MaintenanceReportService maintenanceReportService;
    private final MaintenanceAlertService maintenanceAlertService;
    private final MaintenanceRecordSearchService maintenanceRecordSearchService;
    private final PartsInventoryService partsInventoryService;
    private final PeerForwarder peerForwarder;

    public MaintenanceRecordController(AddMaintenanceTemplateUseCase addMaintenanceTemplateUseCase,
                                       AddMaintenanceRecordUseCase addMaintenanceRecordUseCase,
                                       AircraftRestClientService aircraftClient,
                                       MaintenanceTemplateSearchService maintenanceTemplateSearchService,
                                       MaintenanceRecordProgressService maintenanceRecordProgressService,
                                       MaintenanceReportService maintenanceReportService,
                                       MaintenanceAlertService maintenanceAlertService,
                                       MaintenanceRecordSearchService maintenanceRecordSearchService,
                                       PartsInventoryService partsInventoryService,
                                       PeerForwarder peerForwarder) {
        this.addMaintenanceTemplateUseCase = addMaintenanceTemplateUseCase;
        this.addMaintenanceRecordUseCase = addMaintenanceRecordUseCase;
        this.aircraftClient = aircraftClient;
        this.maintenanceTemplateSearchService = maintenanceTemplateSearchService;
        this.maintenanceRecordProgressService = maintenanceRecordProgressService;
        this.maintenanceReportService = maintenanceReportService;
        this.maintenanceAlertService = maintenanceAlertService;
        this.maintenanceRecordSearchService = maintenanceRecordSearchService;
        this.partsInventoryService = partsInventoryService;
        this.peerForwarder = peerForwarder;
    }

    // WP3 — criar template
    @PostMapping("/templates")
    @PreAuthorize("hasAnyRole('MAINTENANCE_ENGINEER', 'ADMIN')")
    @ResponseStatus(HttpStatus.CREATED)
    public MaintenanceTemplateResponse addTemplate(@Valid @RequestBody AddTemplateRequest request) {
        MaintenanceTemplate template = addMaintenanceTemplateUseCase.execute(
                request.name(),
                request.expectedDuration(),
                request.templateChecklist(),
                MaintenanceType.valueOf(request.operation()),
                MaintenanceAttribute.valueOf(request.attribute())
        );
        return MaintenanceTemplateResponse.from(template);
    }

    // US117 — obter template por id
    @GetMapping("/templates/{id}")
    @PreAuthorize("hasAnyRole('MAINTENANCE_ENGINEER', 'ADMIN', 'AUDITOR')")
    public MaintenanceTemplateResponse getTemplate(@PathVariable Long id, HttpServletRequest request) {
        return maintenanceTemplateSearchService.findByTemplateId(id)
                .map(MaintenanceTemplateResponse::from)
                .orElseGet(() -> peerForwarder.forwardGet(
                        "aircraft-service",
                        "/api/maintenance/templates/" + id,
                        MaintenanceTemplateResponse.class,
                        request.getHeader("Authorization")
                ));
    }

    // US117 — listar templates
    @GetMapping("/templates")
    public List<MaintenanceTemplateResponse> listTemplates() {
        return maintenanceTemplateSearchService.findAll()
                .stream()
                .map(MaintenanceTemplateResponse::from)
                .toList();
    }

    // WP3 — criar registo curto
    @PostMapping("/record")
    @PreAuthorize("hasAnyRole('MAINTENANCE_ENGINEER', 'ADMIN')")
    @ResponseStatus(HttpStatus.CREATED)
    public MaintenanceRecordResponse addRecord(@Valid @RequestBody AddRecordShortRequest request) {
        AircraftClientDTO aircraftDto = aircraftClient
                .findAircraftByRegistration(request.registrationNumber())
                .orElseThrow(() -> new ResourceNotFoundException("Aircraft does not exist in hangar"));

        MaintenanceRecord record = addMaintenanceRecordUseCase.executeShort(
                aircraftDto.aircraftRegistration(),
                request.templateId(),
                request.durationHours(),
                request.description(),
                request.startDate()
        );
        return MaintenanceRecordResponse.from(record);
    }

    // US119 — obter registo por id
    @GetMapping("/records/{id}")
    @PreAuthorize("hasAnyRole('MAINTENANCE_ENGINEER', 'ADMIN', 'AUDITOR')")
    public MaintenanceRecordResponse getRecord(@PathVariable Long id) {
        MaintenanceRecord record = maintenanceRecordProgressService
                .findById(id)
                .orElseThrow(() -> new DomainException("Maintenance Record does not exist"));
        return MaintenanceRecordResponse.from(record);
    }

    // US119 — avançar estado do registo
    @PatchMapping("/records/{id}/status")
    @PreAuthorize("hasAnyRole('MAINTENANCE_ENGINEER', 'ADMIN')")
    public MaintenanceRecordResponse advanceStatus(@PathVariable Long id,
                                                   @Valid @RequestBody UpdateRecordStatusRequest request) {
        MaintenanceRecord record = maintenanceRecordProgressService.advanceStatus(
                id,
                MaintenanceStatus.valueOf(request.status())
        );
        return MaintenanceRecordResponse.from(record);
    }

    // US221 — tempo médio de manutenção por tipo de aeronave
    @GetMapping("/turnaround-average")
    @PreAuthorize("hasAnyRole('MAINTENANCE_ENGINEER', 'ADMIN', 'AUDITOR')")
    public List<TurnaroundAverageResponse> turnaroundAverage() {
        return maintenanceReportService.averageTurnaroundTimePerAircraftType()
                .stream()
                .map(t -> new TurnaroundAverageResponse(t.aircraftType(), t.averageDays()))
                .toList();
    }

    // US219 - atividades de manutencao em curso na frota
    @GetMapping("/ongoing")
    @PreAuthorize("hasAnyRole('MAINTENANCE_ENGINEER', 'ADMIN', 'AUDITOR')")
    public List<MaintenanceRecordResponse> ongoingMaintenanceActivities() {
        return maintenanceReportService.ongoingMaintenanceActivities()
                .stream()
                .map(r -> MaintenanceRecordResponse.from(r, maintenanceTemplateSearchService))
                .toList();
    }

    // US220 - custos de manutencao por aeronave ou modelo
    @GetMapping("/reports/costs")
    @PreAuthorize("hasAnyRole('FLIGHT_PLANNER', 'ADMIN', 'AUDITOR')")
    public List<MaintenanceCostReportResponse> maintenanceCosts(
            @RequestParam(defaultValue = "aircraft") String groupBy) {
        return maintenanceReportService.maintenanceCosts(groupBy)
                .stream()
                .map(r -> new MaintenanceCostReportResponse(r.group(), r.totalCost()))
                .toList();
    }

    // US222 — alertas de manutenção por horas de voo ou dias de calendário
    @GetMapping("/alerts")
    @PreAuthorize("hasAnyRole('FLIGHT_PLANNER', 'MAINTENANCE_ENGINEER', 'ADMIN', 'AUDITOR')")
    public List<MaintenanceAlertResponse> maintenanceAlerts(
            @RequestParam(defaultValue = "180") int calendarDaysThreshold,
            @RequestParam(defaultValue = "500") double flightHoursThreshold) {
        return maintenanceAlertService.findAircraftDueForMaintenance(calendarDaysThreshold, flightHoursThreshold)
                .stream()
                .map(a -> new MaintenanceAlertResponse(
                        a.registrationNumber(),
                        a.aircraftModel(),
                        a.totalFlightHours(),
                        a.lastMaintenanceDate(),
                        a.daysSinceLastMaintenance(),
                        a.alertReason()
                ))
                .toList();
    }

    @PatchMapping("/records/{id}")
    @PreAuthorize("hasAnyRole('MAINTENANCE_ENGINEER', 'ADMIN')")
    public void updateRecord(@PathVariable Long id,@RequestBody ChangeAttributeRequest request) {
        MaintenanceRecord record = maintenanceRecordProgressService
                .findById(id)
                .orElseThrow(() ->
                        new DomainException("Maintenance Record does not exist"));
        if (request.attribute() == null || request.attribute().toString().isBlank()) {
            throw new IllegalArgumentException("Attribute cannot be null or empty");
        }
        maintenanceRecordProgressService.changeRecordAttribute(record,request.attribute());
    }

    @PatchMapping("/records/{id}/complete")
    @PreAuthorize("hasAnyRole('MAINTENANCE_ENGINEER', 'ADMIN')")
    public MaintenanceRecordResponse completeMaintenance(@PathVariable Long id, @RequestBody CompleteRecordRequest request) {
        MaintenanceRecord record = maintenanceRecordProgressService.completeRecord(
                id, request.notes(), request.tasksDone(), request.endDate()
        );
        return MaintenanceRecordResponse.from(record);
    }

    //US117
    @GetMapping("/reports/hours")
    @PreAuthorize("hasAnyRole('FLIGHT_PLANNER', 'ADMIN', 'AUDITOR')")
    public List<MaintenanceHoursReport> maintenanceHours() {
        return maintenanceReportService.totalMaintenanceHoursByAircraft();
    }

    @GetMapping("/records")
    public List<MaintenanceRecordResponse> getRecordsWithFiltering(
            @RequestParam(required = false) String aircraft,
            @RequestParam(required = false) String attribute,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate initialDate,
            @RequestParam(required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
            LocalDate finalDate,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "10") int size) {

        Pageable pageable = PageRequest.of(page, size);

        if (aircraft != null) {
            aircraftClient
                    .findAircraftByRegistration(aircraft)
                    .orElseThrow(() -> new DomainException("Aircraft does not exist"));
        }

        return maintenanceRecordSearchService
                .findRecordsMatchingFilter(aircraft, attribute, initialDate, finalDate, pageable)
                .map(r -> MaintenanceRecordResponse.from(r, maintenanceTemplateSearchService))
                .toList();
    }

    // US226 — inventário de peças usadas em manutenção
    @GetMapping("/parts/inventory")
    @PreAuthorize("hasAnyRole('MAINTENANCE_ENGINEER', 'ADMIN', 'AUDITOR')")
    public List<PartUsageSummaryResponse> partsInventory() {
        return partsInventoryService.getPartsUsageSummary()
                .stream()
                .map(s -> new PartUsageSummaryResponse(
                        s.partSerialNumber(), s.totalQuantityUsed(), s.totalCost(), s.timesUsedInRecords()))
                .toList();
    }

    // US226 — alertas de stock baixo de peças
    @GetMapping("/parts/low-stock")
    @PreAuthorize("hasAnyRole('MAINTENANCE_ENGINEER', 'ADMIN', 'AUDITOR')")
    public List<LowStockAlertResponse> lowStockAlerts(
            @RequestParam(defaultValue = "10") int threshold) {
        return partsInventoryService.getLowStockAlerts(threshold)
                .stream()
                .map(a -> new LowStockAlertResponse(
                        a.partSerialNumber(), a.totalQuantityUsed(), a.timesUsedInRecords(), a.alertMessage()))
                .toList();
    }

    // DTOs
    record AddRecordShortRequest(@NotBlank String registrationNumber,
                                 @NotNull Long templateId,
                                 @NotNull Double durationHours,
                                 @NotBlank String description,
                                 @NotNull @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate startDate) {}

    record AddTemplateRequest(@NotBlank String name,
                              @NotNull Double expectedDuration,
                              @NotNull Map<String, Boolean> templateChecklist,
                              @NotBlank String operation,
                              @NotBlank String attribute) {}

    public record ChangeAttributeRequest(MaintenanceAttribute attribute) {}

    record UpdateRecordStatusRequest(@NotBlank String status) {}

    // Responses
    record MaintenanceTemplateResponse(Long templateId, String name,
                                       Double expectedDuration,
                                       Map<String, Boolean> templateChecklist,
                                       MaintenanceType operation,
                                       MaintenanceAttribute attribute) {
        static MaintenanceTemplateResponse from(MaintenanceTemplate template) {
            return new MaintenanceTemplateResponse(
                    template.getTemplateId(),
                    template.getName(),
                    template.getExpectedDuration(),
                    template.getTemplateChecklist(),
                    template.getOperation(),
                    template.getAttribute()
            );
        }
        static MaintenanceTemplateResponse from(MaintenanceTemplateRedis template) {
            return new MaintenanceTemplateResponse(
                    template.getTemplateId(),
                    template.getName(),
                    template.getExpectedDuration(),
                    template.getTemplateChecklist(),
                    template.getOperation(),
                    template.getAttribute()
            );
        }
        static MaintenanceTemplateResponse from(Long id, MaintenanceTemplateSearchService searchService) {
            MaintenanceTemplateRedis template = searchService.findByTemplateId(id).orElseThrow(() -> new ResourceNotFoundException("Maintenance Template does not exist"));
            return new MaintenanceTemplateResponse(
                    template.getTemplateId(),
                    template.getName(),
                    template.getExpectedDuration(),
                    template.getTemplateChecklist(),
                    template.getOperation(),
                    template.getAttribute()
            );
        }
    }

    record MaintenanceRecordResponse(Long id, String aircraftRegistration,
                                 MaintenanceTemplateResponse template,
                                 Double durationHours, String description,
                                 LocalDate startDate, MaintenanceStatus status,
                                 String notes, Map<String, Boolean> tasksDone,
                                 LocalDate endDate) {
        MaintenanceRecordResponse {
            tasksDone = tasksDone == null ? Map.of() : tasksDone;
        }
        static MaintenanceRecordResponse from(MaintenanceRecord r) {
            DoneList done = r.getDoneList();
            return new MaintenanceRecordResponse(
                    r.getRecordId(), r.getAircraftRegistration(),
                    MaintenanceTemplateResponse.from(r.getMaintenanceTemplate()),
                    r.getDurationHours(), r.getDescription(), r.getStartDate(), r.getStatus(),
                    done != null ? done.getCompletionNotes() : null,
                    done != null ? done.getTasksDone() : null,
                    r.getEndDate());
        }
        static MaintenanceRecordResponse from(MaintenanceRecordRedis r, MaintenanceTemplateSearchService searchService) {
            MaintenanceTemplateResponse templateResponse = MaintenanceTemplateResponse.from(r.getMaintenanceTemplateId(), searchService);
            DoneListRedis done = r.getDoneList();
            return new MaintenanceRecordResponse(
                    r.getRecordId(),
                    r.getAircraftRegistration(),
                    templateResponse,
                    r.getDurationHours(),
                    r.getDescription(),
                    r.getStartDate(),
                    r.getStatus(),
                    done != null ? done.getCompletionNotes() : null,
                    done != null ? done.getTasksDone() : null,
                    r.getEndDate());
        }
    }

    record TurnaroundAverageResponse(String aircraftType, Double averageDays) {}

    record MaintenanceCostReportResponse(String group, Double totalCost) {}

    record MaintenanceAlertResponse(String registrationNumber,
                                    String aircraftModel,
                                    Double totalFlightHours,
                                    LocalDate lastMaintenanceDate,
                                    Long daysSinceLastMaintenance,
                                    String alertReason) {}

    record PartUsageSummaryResponse(String partSerialNumber,
                                    Integer totalQuantityUsed,
                                    Double totalCost,
                                    Long timesUsedInRecords) {}

    record LowStockAlertResponse(String partSerialNumber,
                                 Integer totalQuantityUsed,
                                 Long timesUsedInRecords,
                                 String alertMessage) {}

    public record CompleteRecordRequest(String notes, Map<String, Boolean> tasksDone, LocalDate endDate) {}

}

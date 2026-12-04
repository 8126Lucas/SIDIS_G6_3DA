package com.sidis.airportservice.Airport;

import com.sidis.airportservice.Airport.application.AirportService;
import com.sidis.airportservice.Airport.domain.*;
import com.sidis.airportservice.Airport.application.AirportCsvService;
import com.sidis.airportservice.Airport.infrastructure.client.route.RouteResponse;
import com.sidis.airportservice.exceptions.ResourceNotFoundException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import com.sidis.airportservice.Airport.application.AirportQueryService;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/airports")
public class AirportController {
    private final AirportService airportService;
    private final AirportCsvService airportCsvService;
    private final AirportQueryService airportQueryService;

    public AirportController(AirportService airportService, AirportCsvService airportCsvService, AirportQueryService airportQueryService) {
        this.airportService = airportService;
        this.airportCsvService = airportCsvService;
        this.airportQueryService = airportQueryService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    @PreAuthorize("hasRole('ADMIN')")//US106/US207
    public void registerAirport(@Valid @RequestBody AddAirportRequest request) {
        AirportLocation location = new AirportLocation(
                request.location().city(),
                request.location().longitude(),
                request.location().latitude(),
                request.location().region(),
                request.location().timezone(),
                request.location().country()
        );

        Facilities facilities = new Facilities(
                request.facilities().terminalCount(),
                request.facilities().services(),
                request.facilities().gateCount()
        );

        List<Runway> runways = request.runways().stream()
                .map(runway -> new Runway(
                        null,
                        runway.runwayName(),
                        runway.length(),
                        runway.orientation(),
                        RunwayStatus.valueOf(runway.status())
                ))
                .toList();

        List<Certification> certifications = request.certifications() == null
                ? List.of()
                : request.certifications().stream()
                .map(certification -> new Certification(
                        certification.name(),
                        certification.category(),
                        certification.startsAt(),
                        certification.expiresAt()
                ))
                .toList();

        List<Contact> contacts = request.contacts() == null
                ? List.of()
                : request.contacts().stream()
                .map(contact -> new Contact(
                        ContactType.valueOf(contact.type()),
                        contact.value()
                ))
                .toList();

        Airport airport = new Airport(
                request.iataCode(),
                request.airportType(),
                request.name(),
                AirportStatus.valueOf(request.status()),
                location,
                facilities,
                request.routeDistance(),
                runways,
                certifications,
                contacts,
                request.airportPhotos() == null
                        ? List.of()
                        : request.airportPhotos()
        );
        airportService.execute(airport);
    }

    @PostMapping("/{iataCode}/certifications")
    @ResponseStatus(HttpStatus.CREATED)//US106a
    @PreAuthorize("hasAnyRole('FLIGHT_PLANNER', 'ADMIN')")
    public CertificationResponse addCertification(@PathVariable String iataCode,@Valid @RequestBody AddCertificationRequest request) {
        Certification certification = airportService.addCertification(
                iataCode,
                request.name(),
                request.category(),
                request.startsAt(),
                request.expiresAt()
        );
        return CertificationResponse.from(certification);
    }

    @GetMapping("/{iataCode}")
    @PreAuthorize("hasAnyRole('FLIGHT_PLANNER', 'ADMIN', 'AUDITOR', 'SERVICE')")//US107
    public AirportResponse getAirport(@PathVariable String iataCode) {
        AirportReadModel airport = airportQueryService.getAirportByIata(iataCode)
                .orElseThrow(() -> new ResourceNotFoundException("Airport does not exist"));
        return AirportResponse.from(airport);
    }

    @GetMapping
    @PreAuthorize("hasAnyRole('FLIGHT_PLANNER', 'ADMIN', 'AUDITOR')")//US108
    public List<AirportResponse> searchAirports(
            @RequestParam(required = false) String city,
            @RequestParam(required = false) String country,
            @RequestParam(required = false) String name) {
        return airportQueryService.searchAirports(city, country, name)
                .stream()
                .map(AirportResponse::from)
                .toList();
    }

    @PatchMapping("/{iataCode}/status")
    @PreAuthorize("hasRole('ADMIN')")//US109
    public AirportResponse updateAirportStatus(
            @PathVariable String iataCode,
            @Valid @RequestBody UpdateAirportStatusRequest request) {
        Airport airport = airportService.updateStatus(
                iataCode,
                AirportStatus.valueOf(request.status())
        );
        return AirportResponse.from(airport);
    }

    @PatchMapping("/{iataCode}/details")
    @PreAuthorize("hasAnyRole('FLIGHT_PLANNER', 'ADMIN')")//US208
    public AirportResponse updateAirportDetails(
            @PathVariable String iataCode,
            @Valid @RequestBody UpdateAirportDetailsRequest request) {
        Airport airport = airportService.updateDetails(
                iataCode,
                request.name(),
                request.operationalHours(),
                request.contacts() == null ? List.of() :
                    request.contacts().stream()
                        .map(contact -> new Contact(
                            ContactType.valueOf(contact.type()),
                            contact.value()
                        ))
                        .toList()
        );
        return AirportResponse.from(airport);
    }

    @GetMapping("/{iataCode}/routes")
    @PreAuthorize("hasAnyRole('FLIGHT_PLANNER', 'ADMIN', 'AUDITOR')")//US209
    public List<RouteResponse> getAirportRoutes(@PathVariable String iataCode) {
        return airportQueryService.findRoutesByAirport(iataCode);
    }


    @GetMapping("/busiest")
    @PreAuthorize("hasAnyRole('ADMIN', 'AUDITOR')")//US210
    public List<AirportRouteStatisticResponse> getBusiestAirports() {
        return airportQueryService.busiestAirports()
                .stream()
                .map(AirportRouteStatisticResponse::from)
                .toList();
    }

    @GetMapping("/grouped")
    @PreAuthorize("hasAnyRole('FLIGHT_PLANNER', 'ADMIN', 'AUDITOR')")//US211
    public Map<String, List<AirportResponse>> getGroupedAirports(
            @RequestParam(required = false, defaultValue = "country") String by) {
        return airportQueryService.groupAirportsBy(by)
                .entrySet().stream()
                .collect(java.util.stream.Collectors.toMap(
                        Map.Entry::getKey,
                        e -> e.getValue().stream()
                                .map(AirportResponse::from)
                                .toList()
                ));
    }

    /**
     * Posts the data of airports from a .csv file
     */
    @PostMapping("/import")
    @PreAuthorize("hasRole('ADMIN')")//US225
    public void importCsv(@RequestParam(value = "file", required = false) MultipartFile file) throws Exception {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("CSV file is required");
        }
        List<Airport> airports = airportCsvService.importFile(file.getInputStream());
        airports.forEach(airportService::execute);
    }


    record AddAirportRequest(@NotBlank String iataCode,@NotBlank String airportType,@NotBlank String name,
                             @NotBlank String status, @NotNull @Valid AirportLocationRequest location,
                             @NotNull @Valid FacilitiesRequest facilities,@NotNull Double routeDistance,
                             @NotNull List<RunwayRequest> runways,
                             List<CertificationRequest> certifications,
                             List<ContactRequest> contacts, List<String> airportPhotos) {}

    record AirportLocationRequest(@NotBlank String city,@NotNull Double longitude,
                                  @NotNull Double latitude,@NotBlank String region,@NotBlank String timezone,@NotBlank  String country) {}

    record FacilitiesRequest(@NotNull Integer terminalCount,@NotNull List<String> services,
                             @NotNull Integer gateCount) {}

    record RunwayRequest(String runwayName, Double length, String orientation,
                         String status) {}

    record CertificationRequest(String name, String category,
                                LocalDate startsAt, LocalDate expiresAt) {}

    record ContactRequest(String type, String value) {}

    record AddCertificationRequest(String name, String category, LocalDate startsAt, LocalDate expiresAt) {
        @jakarta.validation.constraints.AssertTrue(
                message = "Expiry date cannot be before start date"
        )
        public boolean isExpiryDateValid() {
            return startsAt == null || expiresAt == null
                    || !expiresAt.isBefore(startsAt);
        }
    }

    record UpdateAirportStatusRequest(String status) {}

    record UpdateAirportDetailsRequest(String name, String operationalHours,
                                          List<ContactRequest> contacts) {}

    public record AirportResponse(String iataCode, String airportType, String name,
            AirportStatus status, AirportLocationResponse location, FacilitiesResponse facilities,
            Double routeDistance, List<RunwayResponse> runways, List<CertificationResponse> certifications,
            List<ContactResponse> contacts, List<String> airportPhotos, String operationalHours) {
        static AirportResponse from(Airport airport) {
            return new AirportResponse(
                    airport.getIataCode(),
                    airport.getAirportType(),
                    airport.getName(),
                    airport.getStatus(),
                    AirportLocationResponse.from(airport.getAirportLocation()),
                    FacilitiesResponse.from(airport.getFacilities()),
                    airport.getRouteDistance(),
                    airport.getAirportRunways().stream()
                            .map(RunwayResponse::from)
                            .toList(),
                    airport.getCertifications().stream()
                            .map(CertificationResponse::from)
                            .toList(),
                    airport.getContacts().stream()
                            .map(ContactResponse::from)
                            .toList(),
                    airport.getAirportPhotos(),
                    airport.getOperationalHours()
            );
        }
        static AirportResponse from(AirportReadModel airport) {
            var location = airport.location();
            var facilities = airport.facilities();

            return new AirportResponse(
                    airport.iataCode(),
                    airport.airportType(),
                    airport.name(),
                    airport.status(),
                    location == null ? null : new AirportLocationResponse(
                            location.city(),
                            location.longitude(),
                            location.latitude(),
                            location.region(),
                            location.timezone(),
                            location.country()
                    ),
                    facilities == null ? null : new FacilitiesResponse(
                            facilities.terminalCount(),
                            facilities.services(),
                            facilities.gateCount()
                    ),
                    airport.routeDistance(),
                    (airport.runways() == null
                            ? List.<AirportReadModel.RunwayData>of()
                            : airport.runways())
                            .stream()
                            .map(runway -> new RunwayResponse(
                                    runway.runwayName(),
                                    runway.length(),
                                    runway.orientation(),
                                    runway.status()
                            ))
                            .toList(),

                    (airport.certifications() == null
                            ? List.<AirportReadModel.CertificationData>of()
                            : airport.certifications())
                            .stream()
                            .map(certification -> new CertificationResponse(
                                    certification.name(),
                                    certification.category(),
                                    certification.startsAt(),
                                    certification.expiresAt()
                            ))
                            .toList(),

                    (airport.contacts() == null
                            ? List.<AirportReadModel.ContactData>of()
                            : airport.contacts())
                            .stream()
                            .map(contact -> new ContactResponse(
                                    contact.type(),
                                    contact.value()
                            ))
                            .toList(),
                    airport.photos() == null ? List.of() : airport.photos(),
                    airport.operationalHours()
            );
        }
    }

    record AirportLocationResponse(String city, Double longitude,
                                   Double latitude, String region, String timezone, String country) {
        static AirportLocationResponse from(AirportLocation location) {
            return new AirportLocationResponse(location.getCity(),
                    location.getLongitude(), location.getLatitude(),
                    location.getRegion(), location.getTimezone(),
                    location.getCountry());
        }
    }

    record FacilitiesResponse(Integer terminalCount, List<String> services,
                              Integer gateCount) {
        static FacilitiesResponse from(Facilities facilities) {
            return new FacilitiesResponse(facilities.getTerminalCount(),
                    facilities.getServices(), facilities.getGateCount());
        }
    }

    record RunwayResponse(String runwayName, Double length,
                          String orientation, RunwayStatus status) {
        static RunwayResponse from(Runway runway) {
            return new RunwayResponse(runway.getRunwayName(),
                    runway.getLength(), runway.getOrientation(),
                    runway.getStatus());
        }
    }

    record CertificationResponse(String name, String category,
                                 LocalDate startsAt, LocalDate expiresAt) {
        static CertificationResponse from(Certification certification) {
            return new CertificationResponse(certification.getName(),
                    certification.getCategory(), certification.getStartsAt(),
                    certification.getExpiresAt());
        }
    }

    record ContactResponse(ContactType type, String value) {
        static ContactResponse from(Contact contact) {
            return new ContactResponse(contact.getType(), contact.getValue());
        }
    }


    record AirportRouteStatisticResponse(String iataCode, String name, Long numberOfRoutes) {
        static AirportRouteStatisticResponse from(AirportQueryService.AirportRouteStatistic stat) {
            return new AirportRouteStatisticResponse(
                    stat.airport().iataCode(),
                    stat.airport().name(),
                    stat.numberOfRoutes()
            );
        }
    }
}
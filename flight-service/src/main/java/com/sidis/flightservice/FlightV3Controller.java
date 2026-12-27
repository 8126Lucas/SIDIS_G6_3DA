package com.sidis.flightservice;

import com.sidis.flightservice.Flight.application.FlightQueryService;
import com.sidis.flightservice.Flight.domain.FlightReadModel;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;

/** A2:
 * {"items": [...], "nextCursor": "..."}. O POST /api/v3/flights está no SfoSagaController.
 */
@RestController
@RequestMapping("/api/v3/flights")
public class FlightV3Controller {

    static final int DEFAULT_LIMIT = 20;
    static final int MAX_LIMIT = 100;

    private final FlightQueryService flightQueryService;

    public FlightV3Controller(FlightQueryService flightQueryService) {
        this.flightQueryService = flightQueryService;
    }

    @GetMapping({"", "/"})
    public FlightPage getFlights(@RequestParam(required = false) String cursor,
                                 @RequestParam(required = false) String limit) {
        int size = limit == null ? DEFAULT_LIMIT : Integer.parseInt(limit);
        if (size < 1 || size > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
        }
        long after = cursor == null ? Long.MIN_VALUE : decode(cursor);

        List<FlightReadModel> found = flightQueryService.findAll().stream()
                .filter(flight -> flight.flightId() != null && flight.flightId() > after)
                .sorted(Comparator.comparing(FlightReadModel::flightId))
                .limit(size + 1L)
                .toList();

        List<FlightReadModel> page = found.subList(0, Math.min(size, found.size()));
        String next = found.size() > size ? encode(page.getLast().flightId()) : null;
        return new FlightPage(page.stream().map(FlightController.FlightResponse::from).toList(), next);
    }

    @GetMapping("/aircraft/{registrationNumber}")
    @PreAuthorize("hasAnyRole('FLIGHT_PLANNER', 'ADMIN', 'AUDITOR', 'SERVICE')")
    public List<FlightController.FlightResponse> getFlightsForAircraft(@PathVariable String registrationNumber) {
        return flightQueryService.getScheduledFlightsForAircraft(registrationNumber).stream()
                .map(FlightController.FlightResponse::from)
                .toList();
    }

    @GetMapping("/reports/route-utilization")
    @PreAuthorize("hasAnyRole('ADMIN', 'AUDITOR')")
    public List<FlightController.RouteUtilizationReportResponse> getRouteUtilizationReport() {
        return flightQueryService.getRouteUtilizationReport().stream()
                .map(FlightController.RouteUtilizationReportResponse::from)
                .toList();
    }

    static String encode(long flightId) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(Long.toString(flightId).getBytes(StandardCharsets.UTF_8));
    }

    private static long decode(String cursor) {
        try {
            return Long.parseLong(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid cursor");
        }
    }

    public record FlightPage(List<FlightController.FlightResponse> items, String nextCursor) {
    }
}

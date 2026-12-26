package com.sidis.aircraftservice.infrastructure.client;

import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Arrays;
import java.util.List;

@Component
@Bulkhead(name = "flightRest")
@CircuitBreaker(name = "flightRest")
public class FlightRestClientService {
    private final RestClient flightClient;

    public FlightRestClientService(RestClient.Builder globalBuilder) {
        this.flightClient = globalBuilder.baseUrl("http://flight-service").build();
    }

    @Retry(name = "flightRest")
    public List<FlightClientDTO> getAllFlights() {
        FlightClientDTO[] flights = flightClient.get()
                .uri("/api/flights")
                .retrieve()
                .body(FlightClientDTO[].class);
        return flights != null ? Arrays.asList(flights) : List.of();
    }

    @Retry(name = "flightRest")
    public List<FlightClientDTO> getFlightsByAircraft(String registration) {
        FlightClientDTO[] flights = flightClient.get()
                .uri("/api/flights/aircraft/" + registration)
                .retrieve()
                .body(FlightClientDTO[].class);

        return flights != null ? Arrays.asList(flights) : List.of();
    }
}

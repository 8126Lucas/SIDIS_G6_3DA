package com.sidis.maintenanceservice.infrastructure.client;

import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.util.*;

@Component
@Bulkhead(name = "aircraftRest")
@CircuitBreaker(name = "aircraftRest")
public class AircraftRestClientService implements AircraftClient {
    private final RestClient aircraftClient;

    public AircraftRestClientService(RestClient.Builder globalBuilder) {
        this.aircraftClient = globalBuilder.baseUrl("http://aircraft-service").build();
    }

    @Retry(name = "aircraftRest")
    public List<AircraftClientDTO> findAll() {
        try {
            AircraftClientDTO[] array = aircraftClient.get()
                    .uri("/api/hangar/aircraft?size=1000")
                    .retrieve()
                    .body(AircraftClientDTO[].class);
            return array != null ? Arrays.asList(array) : new ArrayList<>();
        } catch (HttpClientErrorException e) {
            return new ArrayList<>();
        }
    }

    @Retry(name = "aircraftRest")
    public Optional<AircraftClientDTO> findAircraftByRegistration(String registrationNumber) {
        try {
            AircraftClientDTO dto = aircraftClient.get()
                    .uri("/api/hangar/aircraft/{registrationNumber}", registrationNumber)
                    .retrieve()
                    .body(AircraftClientDTO.class);

            return Optional.ofNullable(dto);
        } catch (HttpClientErrorException.NotFound e) {
            return Optional.empty();
        }
    }

    @Retry(name = "aircraftRest")
    public String findAircraftModelNameByRegistrationNumber(String registrationNumber) {
        try {
            Optional<AircraftClientDTO> dto = findAircraftByRegistration(registrationNumber);
            if(dto.isPresent()) {
                return dto.get().modelName();
            }
            return "";
        } catch(HttpClientErrorException.NotFound e) {
            return "";
        }
    }
}

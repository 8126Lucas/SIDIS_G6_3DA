package com.sidis.maintenanceservice.infrastructure.client;

import java.util.List;
import java.util.Optional;

public interface AircraftClient {
    List<AircraftClientDTO> findAll();
    Optional<AircraftClientDTO> findAircraftByRegistration(String registrationNumber);
    String findAircraftModelNameByRegistrationNumber(String registrationNumber);
}

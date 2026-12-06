package com.sidis.aircraftservice.infrastructure.grpc;

import com.sidis.aircraftservice.Aircraft.domain.AircraftAvailability;
import com.sidis.aircraftservice.Aircraft.domain.AircraftRedis;
import com.sidis.grpc.aircraft.AircraftResponse;
import org.springframework.stereotype.Component;

@Component
public class AircraftGrpcOutboundAdapter {
    public AircraftResponse toProto(AircraftRedis aircraft) {
        AircraftResponse.Builder builder = AircraftResponse.newBuilder();

        if (aircraft.getRegistrationNumber() != null) {
            builder.setRegistrationNumber(aircraft.getRegistrationNumber());
        }
        if (aircraft.getStatus() != null) {
            builder.setStatus(aircraft.getStatus().name());
            builder.setReadyForFlight(aircraft.getStatus() == AircraftAvailability.AVAILABLE);
        }
        if (aircraft.getManufacturingDate() != null) {
            builder.setManufacturingDate(aircraft.getManufacturingDate().toString());
        }
        if (aircraft.getTotalOperationalHours() != null) {
            builder.setTotalOperationalHours(aircraft.getTotalOperationalHours());
        }
        if (aircraft.getTotalFlightHours() != null) {
            builder.setTotalFlightHours(aircraft.getTotalFlightHours());
        }
        if (aircraft.getModelName() != null) {
            builder.setModelName(aircraft.getModelName());
        }
        if (aircraft.getMeanRange() != null) {
            builder.setMaximumRangeKm(aircraft.getMeanRange());
        }
        return builder.build();
    }
}
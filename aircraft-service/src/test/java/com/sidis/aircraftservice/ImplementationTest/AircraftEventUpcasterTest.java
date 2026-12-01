package com.sidis.aircraftservice.ImplementationTest;

import com.sidis.aircraftservice.Aircraft.domain.Aircraft;
import com.sidis.aircraftservice.Aircraft.domain.AircraftAvailability;
import com.sidis.aircraftservice.Aircraft.domain.AircraftEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AircraftEventUpcasterTest {

    @Test
    void shouldUpcastLegacyV1RegisteredEventAndApplySpecsUpdated() {
        AircraftEvent legacyRegistered = new AircraftEvent();
        legacyRegistered.setAggregateId("CS-OLD");
        legacyRegistered.setVersion(1);
        legacyRegistered.setEventType("AircraftRegistered");
        legacyRegistered.setSchemaVersion(1);
        legacyRegistered.setPayload("""
                {
                  "model": {"modelName": "A320neo", "manufacturer": "Airbus"},
                  "manufacturingDate": "2020-01-15",
                  "totalOperationalHours": 500.0,
                  "totalFlightHours": 400.0
                }
                """);

        AircraftEvent specsUpdated = new AircraftEvent();
        specsUpdated.setAggregateId("CS-OLD");
        specsUpdated.setVersion(2);
        specsUpdated.setEventType("AircraftSpecsUpdated");
        specsUpdated.setSchemaVersion(1);
        specsUpdated.setPayload("""
                {
                  "seatingPack": {"seatingCapacity": 180, "seatingOrientation": "3-3"},
                  "meanRange": 6300.0
                }
                """);

        Aircraft aircraft = Aircraft.rehydrate(List.of(legacyRegistered, specsUpdated));

        assertThat(aircraft.getRegistrationNumber()).isEqualTo("CS-OLD");
        assertThat(aircraft.getVersion()).isEqualTo(2);
        assertThat(aircraft.getStatus()).isEqualTo(AircraftAvailability.INACTIVE);
        assertThat(aircraft.getMeanRange()).isEqualTo(6300.0);
        assertThat(aircraft.getSeatingPack()).isNotNull();
        assertThat(aircraft.getSeatingPack().getSeatingCapacity()).isEqualTo(180);
    }
}
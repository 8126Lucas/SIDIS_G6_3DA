package com.sidis.aircraftservice.ImplementationTest;

import com.sidis.aircraftservice.Aircraft.domain.AircraftAvailability;
import com.sidis.aircraftservice.Aircraft.domain.AircraftEvent;
import com.sidis.aircraftservice.Aircraft.domain.AircraftRedis;
import com.sidis.aircraftservice.Aircraft.infrastructure.AircraftEventJpaRepository;
import com.sidis.aircraftservice.Aircraft.infrastructure.AircraftQueryRepository;
import com.sidis.aircraftservice.infrastructure.messaging.AircraftRedisProjector;
import com.sidis.aircraftservice.infrastructure.messaging.AircraftSyncEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AircraftRedisProjectorTest {
    @Mock
    private AircraftEventJpaRepository eventRepository;
    @Mock
    private AircraftQueryRepository aircraftQueryRepository;
    @InjectMocks
    private AircraftRedisProjector projector;

    @Test
    void shouldUpdateExistingAircraftInRedis() {
        String registration = "CS-TST";
        AircraftRedis existingAircraft = new AircraftRedis(registration, "OLD-MODEL",
                AircraftAvailability.INACTIVE, LocalDate.of(2019, 1, 1), 100.0,
                80.0, 2000.0, List.of("OLD-FEATURE"), null,
                null, null);

        AircraftSyncEvent event = new AircraftSyncEvent(registration, "A320",
                AircraftAvailability.AVAILABLE.name(), LocalDate.of(2020, 5, 10),
                1500.0, 1200.0, 3000.0, List.of("GPS", "AUTOPILOT"));

        when(aircraftQueryRepository.findById(registration)).thenReturn(Optional.of(existingAircraft));
        projector.syncAircraftToRedis(event);

        assertThat(existingAircraft.getRegistrationNumber()).isEqualTo(registration);
        assertThat(existingAircraft.getModelName()).isEqualTo("A320");
        assertThat(existingAircraft.getStatus()).isEqualTo(AircraftAvailability.AVAILABLE);
        assertThat(existingAircraft.getManufacturingDate()).isEqualTo(LocalDate.of(2020, 5, 10));
        assertThat(existingAircraft.getTotalOperationalHours()).isEqualTo(1500.0);
        assertThat(existingAircraft.getTotalFlightHours()).isEqualTo(1200.0);
        assertThat(existingAircraft.getMeanRange()).isEqualTo(3000.0);
        assertThat(existingAircraft.getFeatures()).containsExactly("GPS", "AUTOPILOT");

        verify(aircraftQueryRepository).findById(registration);
        verify(aircraftQueryRepository).save(existingAircraft);
    }

    @Test
    void shouldCreateNewAircraftWhenItDoesNotExistInRedis() {
        String registration = "CS-NEW";
        AircraftSyncEvent event = new AircraftSyncEvent(registration, "A320", AircraftAvailability.AVAILABLE.name(),
                LocalDate.of(2022, 1, 15), 100.0, 80.0,
                2500.0, List.of("GPS"));

        when(aircraftQueryRepository.findById(registration)).thenReturn(Optional.empty());

        projector.syncAircraftToRedis(event);

        ArgumentCaptor<AircraftRedis> captor = ArgumentCaptor.forClass(AircraftRedis.class);
        verify(aircraftQueryRepository).save(captor.capture());
        AircraftRedis savedAircraft = captor.getValue();

        assertThat(savedAircraft.getRegistrationNumber()).isEqualTo(registration);
        assertThat(savedAircraft.getModelName()).isEqualTo("A320");
        assertThat(savedAircraft.getStatus()).isEqualTo(AircraftAvailability.AVAILABLE);
        assertThat(savedAircraft.getManufacturingDate()).isEqualTo(LocalDate.of(2022, 1, 15));
        assertThat(savedAircraft.getTotalOperationalHours()).isEqualTo(100.0);
        assertThat(savedAircraft.getTotalFlightHours()).isEqualTo(80.0);
        assertThat(savedAircraft.getMeanRange()).isEqualTo(2500.0);
        assertThat(savedAircraft.getFeatures()).containsExactly("GPS");
    }

    @Test
    void shouldNotSaveAircraftWhenStatusIsInvalid() {
        AircraftSyncEvent event = new AircraftSyncEvent("CS-ERR", "A320",
                "INVALID_STATUS", LocalDate.of(2022, 1, 15),
                100.0, 80.0, 2500.0, List.of("GPS"));

        when(aircraftQueryRepository.findById("CS-ERR")).thenReturn(Optional.empty());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class, () -> projector.syncAircraftToRedis(event));
        verify(aircraftQueryRepository, never()).save(any());
    }

    @Test
    void shouldRebuildRedisFromEventStore() {
        AircraftEvent e1 = new AircraftEvent();
        e1.setAggregateId("CS-TUA");
        e1.setVersion(1);
        e1.setEventType("AircraftRegistered");
        e1.setSchemaVersion(1);
        e1.setPayload("""
                {
                  "model": {"modelName": "737-800", "manufacturer": "Boeing"},
                  "manufacturingDate": "2018-05-10",
                  "totalOperationalHours": 12500.0,
                  "totalFlightHours": 9800.0
                }
                """);

        AircraftEvent e2 = new AircraftEvent();
        e2.setAggregateId("CS-TUA");
        e2.setVersion(2);
        e2.setEventType("AircraftActivated");
        e2.setSchemaVersion(1);
        e2.setPayload("{\"status\": \"AVAILABLE\"}");

        AircraftEvent e3 = new AircraftEvent();
        e3.setAggregateId("CS-TUA");
        e3.setVersion(3);
        e3.setEventType("AircraftFeatureAdded");
        e3.setSchemaVersion(1);
        e3.setPayload("{\"feature\": \"Wi-Fi\"}");

        when(eventRepository.findAllByOrderByAggregateIdAscVersionAsc())
                .thenReturn(List.of(e1, e2, e3));
        projector.rebuildFromEventStore();
        verify(aircraftQueryRepository).deleteAll();
        ArgumentCaptor<AircraftRedis> captor = ArgumentCaptor.forClass(AircraftRedis.class);
        verify(aircraftQueryRepository).save(captor.capture());

        AircraftRedis rebuilt = captor.getValue();
        assertThat(rebuilt.getRegistrationNumber()).isEqualTo("CS-TUA");
        assertThat(rebuilt.getModelName()).isEqualTo("737-800");
        assertThat(rebuilt.getStatus()).isEqualTo(AircraftAvailability.AVAILABLE);
        assertThat(rebuilt.getTotalOperationalHours()).isEqualTo(12500.0);
        assertThat(rebuilt.getTotalFlightHours()).isEqualTo(9800.0);
        assertThat(rebuilt.getMeanRange()).isEqualTo(0.0);
        assertThat(rebuilt.getFeatures()).containsExactly("Wi-Fi");
    }
}
package com.sidis.aircraftservice.ImplementationTest;

import com.sidis.aircraftservice.Aircraft.HangarTemporalController;
import com.sidis.aircraftservice.Aircraft.domain.Aircraft;
import com.sidis.aircraftservice.Aircraft.domain.AircraftAvailability;
import com.sidis.aircraftservice.Aircraft.domain.AircraftEvent;
import com.sidis.aircraftservice.Aircraft.infrastructure.EventStoreImpl;
import com.sidis.aircraftservice.exceptions.GlobalExceptionHandler;
import com.sidis.aircraftservice.exceptions.ResourceNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class HangarTemporalControllerTest {

    private MockMvc mockMvc;

    @Mock
    private EventStoreImpl eventStore;

    @InjectMocks
    private HangarTemporalController controller;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    void shouldReturnTemporalStateWhenValidInstantProvided() throws Exception {
        String isoInstant = "2026-12-03T14:30:00Z";
        LocalDateTime expectedLocal = LocalDateTime.ofInstant(Instant.parse(isoInstant), ZoneId.systemDefault());

        AircraftEvent e1 = new AircraftEvent();
        e1.setAggregateId("CS-TUA");
        e1.setVersion(1);
        e1.setEventType("AircraftRegistered");
        e1.setPayload("{\"status\": \"AVAILABLE\", \"totalFlightHours\": 120.0}");
        Aircraft mockAircraft = Aircraft.rehydrate(List.of(e1));

        when(eventStore.loadAt(eq("CS-TUA"), eq(expectedLocal))).thenReturn(mockAircraft);

        mockMvc.perform(get("/api/v3/aircraft/CS-TUA/state")
                .param("at", isoInstant))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.registrationNumber").value("CS-TUA"))
                .andExpect(jsonPath("$.status").value(AircraftAvailability.AVAILABLE.name()))
                .andExpect(jsonPath("$.version").value(1));
    }

    @Test
    void shouldReturn404WhenNoHistoryExistsAtInstant() throws Exception {
        String isoInstant = "2020-01-01T00:00:00Z";
        LocalDateTime expectedLocal = LocalDateTime.ofInstant(Instant.parse(isoInstant), ZoneId.systemDefault());

        when(eventStore.loadAt(eq("CS-TUA"), eq(expectedLocal)))
                .thenThrow(new ResourceNotFoundException("No aircraft history found"));

        mockMvc.perform(get("/api/v3/aircraft/CS-TUA/state")
                .param("at", isoInstant))
                .andExpect(status().isNotFound());
    }

    @Test
    void shouldReturn400WhenInstantFormatIsInvalid() throws Exception {
        mockMvc.perform(get("/api/v3/aircraft/CS-TUA/state")
                .param("at", "not-a-timestamp"))
                .andExpect(status().isBadRequest());
    }
}
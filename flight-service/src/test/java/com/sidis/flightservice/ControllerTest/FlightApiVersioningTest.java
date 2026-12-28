package com.sidis.flightservice.ControllerTest;

import com.sidis.flightservice.Flight.application.AircraftSearchService;
import com.sidis.flightservice.Flight.application.FlightQueryService;
import com.sidis.flightservice.Flight.application.FlightService;
import com.sidis.flightservice.Flight.domain.FlightReadModel;
import com.sidis.flightservice.Flight.domain.FlightStatus;
import com.sidis.flightservice.FlightController;
import com.sidis.flightservice.FlightV3Controller;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest({FlightController.class, FlightV3Controller.class})
class FlightApiVersioningTest {
    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private FlightService flightService;

    @MockBean
    private AircraftSearchService aircraftSearchService;

    @MockBean
    private FlightQueryService flightQueryService;

    @Test
    @WithMockUser
    void v2KeepsThePlainArrayAndAnnouncesDeprecation() throws Exception {
        when(flightQueryService.findAll()).thenReturn(List.of(flight(1L)));

        mockMvc.perform(get("/api/flights"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].flightId").value(1))
                .andExpect(header().string("Deprecation", "@1798761600"))
                .andExpect(header().string("Sunset", "Thu, 01 Jul 2027 00:00:00 GMT"))
                .andExpect(header().string("Link", "</api/v3/flights>; rel=\"successor-version\""));
    }

    @Test
    @WithMockUser
    void v3PagesThroughTheCollectionInFlightIdOrder() throws Exception {
        when(flightQueryService.findAll()).thenReturn(List.of(flight(3L), flight(1L), flight(2L)));
        String afterSecond = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("2".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(get("/api/v3/flights").param("limit", "2"))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Deprecation"))
                .andExpect(header().doesNotExist("Sunset"))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].flightId").value(1))
                .andExpect(jsonPath("$.items[1].flightId").value(2))
                .andExpect(jsonPath("$.nextCursor").value(afterSecond));

        mockMvc.perform(get("/api/v3/flights").param("limit", "2").param("cursor", afterSecond))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].flightId").value(3))
                .andExpect(jsonPath("$.nextCursor").isEmpty());
    }

    @Test
    @WithMockUser
    void v3RejectsInvalidPaginationParameters() throws Exception {
        mockMvc.perform(get("/api/v3/flights").param("limit", "0")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v3/flights").param("limit", "101")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v3/flights").param("limit", "abc")).andExpect(status().isBadRequest());
        mockMvc.perform(get("/api/v3/flights").param("cursor", "!!!")).andExpect(status().isBadRequest());
    }

    private static FlightReadModel flight(long id) {
        return new FlightReadModel(id, null, "CS-TUA", FlightStatus.SCHEDULED,
                LocalDateTime.of(2027, 2, 1, 10, 0), LocalDateTime.of(2027, 2, 1, 12, 0), null, null, 0L);
    }
}

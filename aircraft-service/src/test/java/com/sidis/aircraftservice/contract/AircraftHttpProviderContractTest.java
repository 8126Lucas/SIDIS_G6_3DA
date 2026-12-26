package com.sidis.aircraftservice.contract;

import com.sidis.aircraftservice.Aircraft.HangarController;
import com.sidis.aircraftservice.Aircraft.application.*;
import com.sidis.aircraftservice.Aircraft.domain.*;
import com.sidis.aircraftservice.AircraftCatalog.application.AircraftModelSearchService;
import com.sidis.aircraftservice.infrastructure.client.*;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A resposta HTTP consultada pelo orquestrador cumpre o contrato. */
class AircraftHttpProviderContractTest {

    @Test
    void aircraftResponseMatchesContract() throws Exception {
        AircraftSearchService search = mock(AircraftSearchService.class);
        when(search.spotAircraftInHangar("CS-TQA")).thenReturn(Optional.of(new AircraftRedis(
                "CS-TQA", "A320", AircraftAvailability.AVAILABLE, LocalDate.of(2020, 1, 1),
                1500.0, 1200.0, 5000.0, List.of("GPS"), null, null, null)));
        var controller = new HangarController(
                mock(AddAircraftUseCase.class),
                mock(AircraftModelSearchService.class),
                mock(AircraftLifeCycleUpdaterService.class),
                search,
                mock(RouteClient.class),
                mock(RouteSearchService.class),
                mock(FlightRestClientService.class),
                mock(FuelEfficiencyService.class),
                mock(PeerForwarder.class));

        var body = MockMvcBuilders.standaloneSetup(controller)
                // Datas em texto ISO-8601, como na aplicação (Spring Boot)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(Jackson2ObjectMapperBuilder.json()
                        .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                        .build()))
                .build()
                .perform(get("/api/hangar/aircraft/{registrationNumber}", "CS-TQA"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();

        Contracts.assertMatches("http/aircraft.schema.json", Contracts.json(body));
    }
}

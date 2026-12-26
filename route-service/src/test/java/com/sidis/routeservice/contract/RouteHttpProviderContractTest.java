package com.sidis.routeservice.contract;

import com.sidis.routeservice.Route.application.RouteExportService;
import com.sidis.routeservice.Route.application.RouteQueryService;
import com.sidis.routeservice.Route.application.RouteService;
import com.sidis.routeservice.Route.domain.RouteReadModel;
import com.sidis.routeservice.Route.domain.RouteStatus;
import com.sidis.routeservice.Route.domain.RouteType;
import com.sidis.routeservice.RouteController;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDate;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** A rota consultada pelo orquestrador cumpre o contrato. */
class RouteHttpProviderContractTest {

    @Test
    void routeResponseMatchesContract() throws Exception {
        RouteQueryService queries = mock(RouteQueryService.class);
        when(queries.getRouteDetails(10L)).thenReturn(new RouteReadModel(10L, "OPO-LIS", RouteStatus.ACTIVE,
                RouteType.DIRECT, new RouteReadModel.AirportData("OPO", null),
                new RouteReadModel.AirportData("LIS", null),
                new RouteReadModel.HistoryData(LocalDate.of(2026, 1, 1), null, 3), 1.0, 300.0,
                new RouteReadModel.RequirementsData(500.0, 100), 0L));
        var controller = new RouteController(mock(RouteService.class), queries, mock(RouteExportService.class));

        var body = MockMvcBuilders.standaloneSetup(controller)
                // Datas em texto ISO-8601, como na aplicação (Spring Boot)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(Jackson2ObjectMapperBuilder.json()
                        .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                        .build()))
                .build()
                .perform(get("/api/routes/{routeId}", 10))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();

        Contracts.assertMatches("http/route.schema.json", Contracts.json(body));
    }
}

package com.sidis.routeservice.contract;

import au.com.dius.pact.provider.junitsupport.loader.PactFolder;
import au.com.dius.pact.provider.junit5.PactVerificationContext;
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider;
import au.com.dius.pact.provider.junitsupport.Provider;
import au.com.dius.pact.provider.junitsupport.State;
import au.com.dius.pact.provider.spring.spring6.Spring6MockMvcTestTarget;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sidis.routeservice.Route.application.RouteExportService;
import com.sidis.routeservice.Route.application.RouteQueryService;
import com.sidis.routeservice.Route.application.RouteService;
import com.sidis.routeservice.Route.domain.AirportReference;
import com.sidis.routeservice.Route.domain.Route;
import com.sidis.routeservice.Route.domain.RouteHistory;
import com.sidis.routeservice.Route.domain.RouteReadModel;
import com.sidis.routeservice.Route.domain.RouteRequirements;
import com.sidis.routeservice.Route.domain.RouteStatus;
import com.sidis.routeservice.Route.domain.RouteType;
import com.sidis.routeservice.RouteController;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDate;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Routes cumpre o que Flight Operations espera. */
@Provider("route-service")
@PactFolder("../contracts/pacts")
class RouteProviderPactTest {

    private final RouteService routes = mock(RouteService.class);
    private final RouteQueryService queries = mock(RouteQueryService.class);

    @BeforeEach
    void target(PactVerificationContext context) {
        var controller = new RouteController(routes, queries, mock(RouteExportService.class));
        var mapper = Jackson2ObjectMapperBuilder.json()
                .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .build();
        context.setTarget(new Spring6MockMvcTestTarget(MockMvcBuilders.standaloneSetup(controller)
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build()));
    }

    @TestTemplate
    @ExtendWith(PactVerificationInvocationContextProvider.class)
    void verify(PactVerificationContext context) {
        context.verifyInteraction();
    }

    @State("route 10 is active")
    void activeRoute() {
        when(queries.getRouteDetails(10L)).thenReturn(new RouteReadModel(10L, "OPO-LIS", RouteStatus.ACTIVE,
                RouteType.DIRECT, new RouteReadModel.AirportData("OPO", null),
                new RouteReadModel.AirportData("LIS", null),
                new RouteReadModel.HistoryData(LocalDate.of(2026, 1, 1), null, 3), 1.0, 300.0,
                new RouteReadModel.RequirementsData(500.0, 100), 0L));

        var updated = mock(Route.class);
        when(updated.getRouteId()).thenReturn(10L);
        when(updated.getOriginAirport()).thenReturn(mock(AirportReference.class));
        when(updated.getDestinationAirport()).thenReturn(mock(AirportReference.class));
        when(updated.getRouteRequirements()).thenReturn(mock(RouteRequirements.class));
        when(updated.getRouteHistory()).thenReturn(mock(RouteHistory.class));
        when(routes.updateRoute(eq(10L), any(), any(), any(), any())).thenReturn(updated);
    }
}

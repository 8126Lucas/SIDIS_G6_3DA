package com.sidis.airportservice.contract;

import au.com.dius.pact.provider.junitsupport.loader.PactFolder;
import au.com.dius.pact.provider.junit5.PactVerificationContext;
import au.com.dius.pact.provider.junit5.PactVerificationInvocationContextProvider;
import au.com.dius.pact.provider.junitsupport.Provider;
import au.com.dius.pact.provider.junitsupport.State;
import au.com.dius.pact.provider.spring.spring6.Spring6MockMvcTestTarget;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sidis.airportservice.Airport.AirportController;
import com.sidis.airportservice.Airport.application.AirportCsvService;
import com.sidis.airportservice.Airport.application.AirportQueryService;
import com.sidis.airportservice.Airport.application.AirportService;
import com.sidis.airportservice.Airport.domain.AirportReadModel;
import com.sidis.airportservice.Airport.domain.AirportStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Airports cumpre o que Flight Operations espera. */
@Provider("airport-service")
@PactFolder("../contracts/pacts")
class AirportProviderPactTest {

    private final AirportQueryService queries = mock(AirportQueryService.class);

    @BeforeEach
    void target(PactVerificationContext context) {
        var controller = new AirportController(mock(AirportService.class), mock(AirportCsvService.class), queries);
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

    @State("airport OPO is operational")
    void operationalAirport() {
        when(queries.getAirportByIata("OPO")).thenReturn(Optional.of(new AirportReadModel("OPO", "INTERNATIONAL",
                "Porto", AirportStatus.OPERATIONAL, null, null, 0.0, null, null, null, null, "24h", 0L)));
    }
}

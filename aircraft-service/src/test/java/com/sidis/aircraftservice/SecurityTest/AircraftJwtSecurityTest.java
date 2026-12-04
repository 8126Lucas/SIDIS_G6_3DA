package com.sidis.aircraftservice.SecurityTest;

import com.sidis.aircraftservice.Aircraft.HangarController;
import com.sidis.aircraftservice.infrastructure.security.JwtDecoderConfig;
import com.sidis.aircraftservice.infrastructure.security.AircraftSecurityConfig;
import com.sidis.aircraftservice.Aircraft.application.AddAircraftUseCase;
import com.sidis.aircraftservice.Aircraft.application.AircraftLifeCycleUpdaterService;
import com.sidis.aircraftservice.Aircraft.application.AircraftSearchService;
import com.sidis.aircraftservice.Aircraft.application.FuelEfficiencyService;
import com.sidis.aircraftservice.Aircraft.application.RouteSearchService;
import com.sidis.aircraftservice.AircraftCatalog.application.AircraftModelSearchService;
import com.sidis.aircraftservice.infrastructure.client.FlightRestClientService;
import com.sidis.aircraftservice.infrastructure.client.PeerForwarder;
import com.sidis.aircraftservice.infrastructure.client.RouteRestClientService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WP4 (#58): o aircraft-service é um resource server. Valida o JWT localmente (assinatura, issuer,
 * audience e expiração) e autoriza por endpoint com os realm roles do Keycloak.
 */
@WebMvcTest(HangarController.class)
@Import({AircraftSecurityConfig.class, AircraftJwtSecurityTest.TestDecoder.class})
class AircraftJwtSecurityTest {

    private static final String AUDIENCE = "aircraft-service";

    @TestConfiguration
    static class TestDecoder {
        @Bean
        JwtDecoder jwtDecoder() {
            NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(TestJwts.publicKey()).build();
            decoder.setJwtValidator(JwtDecoderConfig.validator(TestJwts.ISSUER, AUDIENCE));
            return decoder;
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private AddAircraftUseCase addAircraftUseCase;
    @MockBean
    private AircraftModelSearchService aircraftModelSearchService;
    @MockBean
    private AircraftLifeCycleUpdaterService aircraftLifeCycleUpdaterService;
    @MockBean
    private AircraftSearchService aircraftSearchService;
    @MockBean
    private RouteRestClientService routeRestClientService;
    @MockBean
    private RouteSearchService routeSearchService;
    @MockBean
    private FlightRestClientService flightRestClientService;
    @MockBean
    private FuelEfficiencyService fuelEfficiencyService;
    @MockBean
    private PeerForwarder peerForwarder;

    @Test
    void shouldReturn401WithoutToken() throws Exception {
        mockMvc.perform(get("/api/hangar/analytics/fuel-efficiency")).andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn401WithExpiredToken() throws Exception {
        getWith("/api/hangar/analytics/fuel-efficiency", TestJwts.expired(AUDIENCE, "admin", "ADMIN")).andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn401WithWrongIssuer() throws Exception {
        getWith("/api/hangar/analytics/fuel-efficiency", TestJwts.withIssuer("http://evil.example/realms/aisafe", AUDIENCE, "admin", "ADMIN"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn401WhenTokenIsForAnotherAudience() throws Exception {
        getWith("/api/hangar/analytics/fuel-efficiency", TestJwts.token("some-other-service", "admin", "ADMIN")).andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn403WithWrongRole() throws Exception {
        getWith("/api/hangar/analytics/fuel-efficiency", TestJwts.token(AUDIENCE, "planner", "FLIGHT_PLANNER")).andExpect(status().isForbidden());
    }

    @Test
    void shouldReturn200WithRightRole() throws Exception {
        getWith("/api/hangar/analytics/fuel-efficiency", TestJwts.token(AUDIENCE, "user", "AUDITOR")).andExpect(status().isOk());
    }

    @Test
    void shouldReturn200ForAdmin() throws Exception {
        getWith("/api/hangar/analytics/fuel-efficiency", TestJwts.token(AUDIENCE, "admin", "ADMIN")).andExpect(status().isOk());
    }

    @Test
    void shouldReturn403WhenServiceTokenCallsUserOnlyEndpoint() throws Exception {
        getWith("/api/hangar/analytics/fuel-efficiency", TestJwts.token(AUDIENCE, "service-account-flight-service", "SERVICE"))
                .andExpect(status().isForbidden());
    }

    @Test
    void shouldAcceptServiceTokenOnInternalEndpoint() throws Exception {
        // chamado por outro serviço com o token de serviço (Client Credentials)
        getWith("/api/hangar/analytics/status-summary", TestJwts.token(AUDIENCE, "service-account-flight-service", "SERVICE"))
                .andExpect(status().isOk());
    }

    @Test
    void shouldRejectInternalEndpointWithoutServiceToken() throws Exception {
        mockMvc.perform(get("/api/hangar/analytics/status-summary")).andExpect(status().isUnauthorized());
    }

    private ResultActions getWith(String url, String token) throws Exception {
        return mockMvc.perform(get(url).header("Authorization", "Bearer " + token));
    }
}

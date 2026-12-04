package com.sidis.flightservice.SecurityTest;

import com.sidis.flightservice.Flight.application.AircraftSearchService;
import com.sidis.flightservice.Flight.application.FlightQueryService;
import com.sidis.flightservice.Flight.application.FlightService;
import com.sidis.flightservice.Flight.infrastructure.security.FlightSecurityConfig;
import com.sidis.flightservice.Flight.infrastructure.security.JwtDecoderConfig;
import com.sidis.flightservice.FlightController;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.List;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * WP4 (#58): o flight-service é um resource server. Valida o JWT localmente (assinatura, issuer,
 * audience e expiração) e autoriza por endpoint com os realm roles do Keycloak.
 */
@WebMvcTest(FlightController.class)
@Import({FlightSecurityConfig.class, FlightJwtSecurityTest.TestDecoder.class})
class FlightJwtSecurityTest {

    private static final String AUDIENCE = "flight-service";
    private static final String SCHEDULE_BODY = """
            {"routeId":1,"aircraftRegistrationNumber":"CS-TUA",
             "scheduledDeparture":"2027-01-01T10:00:00","scheduledArrival":"2027-01-01T12:00:00"}""";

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
    private FlightService flightService;
    @MockBean
    private AircraftSearchService aircraftSearchService;
    @MockBean
    private FlightQueryService flightQueryService;

    // ---- 401: token em falta ou inválido ----

    @Test
    void shouldReturn401WithoutToken() throws Exception {
        mockMvc.perform(get("/api/flights")).andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn401WithExpiredToken() throws Exception {
        getWith("/api/flights", TestJwts.expired(AUDIENCE, "planner", "FLIGHT_PLANNER"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn401WithWrongIssuer() throws Exception {
        getWith("/api/flights", TestJwts.withIssuer("http://evil.example/realms/aisafe", AUDIENCE, "planner", "FLIGHT_PLANNER"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn401WhenTokenIsForAnotherAudience() throws Exception {
        getWith("/api/flights", TestJwts.token("airport-service", "planner", "FLIGHT_PLANNER"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn401WhenSignatureIsNotFromTheRealm() throws Exception {
        getWith("/api/flights", TestJwts.signedByUnknownKey(AUDIENCE, "planner", "FLIGHT_PLANNER"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn401WithMalformedToken() throws Exception {
        getWith("/api/flights", "not-a-jwt").andExpect(status().isUnauthorized());
    }

    // ---- 403: token válido, role errado ----

    @Test
    void shouldReturn403WhenMaintenanceEngineerSchedulesFlight() throws Exception {
        postWith("/api/flights/scheduled", TestJwts.token(AUDIENCE, "engineer", "MAINTENANCE_ENGINEER"))
                .andExpect(status().isForbidden());
    }

    @Test
    void shouldReturn403WhenAuditorTriesToWrite() throws Exception {
        postWith("/api/flights/scheduled", TestJwts.token(AUDIENCE, "auditor", "AUDITOR"))
                .andExpect(status().isForbidden());
    }

    @Test
    void shouldReturn403WhenFlightPlannerReadsAdminReport() throws Exception {
        getWith("/api/flights/reports/route-utilization", TestJwts.token(AUDIENCE, "planner", "FLIGHT_PLANNER"))
                .andExpect(status().isForbidden());
    }

    @Test
    void shouldReturn403WhenServiceTokenCallsUserOnlyEndpoint() throws Exception {
        postWith("/api/flights/scheduled", TestJwts.token(AUDIENCE, "service-account-aircraft-service", "SERVICE"))
                .andExpect(status().isForbidden());
    }

    // ---- 200: role certo ----

    @Test
    void shouldReturn200ForAnyAuthenticatedRoleOnFlightList() throws Exception {
        when(flightQueryService.findAll()).thenReturn(List.of());
        getWith("/api/flights", TestJwts.token(AUDIENCE, "engineer", "MAINTENANCE_ENGINEER"))
                .andExpect(status().isOk());
    }

    @Test
    void shouldReturn200WhenFlightPlannerReadsFlightsOfAircraft() throws Exception {
        when(flightQueryService.getScheduledFlightsForAircraft("CS-TUA")).thenReturn(List.of());
        getWith("/api/flights/aircraft/CS-TUA", TestJwts.token(AUDIENCE, "planner", "FLIGHT_PLANNER"))
                .andExpect(status().isOk());
    }

    @Test
    void shouldReturn200WhenAuditorReadsAdminReport() throws Exception {
        when(flightQueryService.getRouteUtilizationReport()).thenReturn(List.of());
        getWith("/api/flights/reports/route-utilization", TestJwts.token(AUDIENCE, "auditor", "AUDITOR"))
                .andExpect(status().isOk());
    }

    @Test
    void shouldReturn200WhenServiceTokenCallsInternalEndpoint() throws Exception {
        when(flightQueryService.getScheduledFlightsForAircraft("CS-TUA")).thenReturn(List.of());
        getWith("/api/flights/aircraft/CS-TUA", TestJwts.token(AUDIENCE, "service-account-aircraft-service", "SERVICE"))
                .andExpect(status().isOk());
    }

    private ResultActions getWith(String url, String token) throws Exception {
        return mockMvc.perform(get(url).header("Authorization", "Bearer " + token));
    }

    private ResultActions postWith(String url, String token) throws Exception {
        return mockMvc.perform(post(url).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(SCHEDULE_BODY));
    }
}

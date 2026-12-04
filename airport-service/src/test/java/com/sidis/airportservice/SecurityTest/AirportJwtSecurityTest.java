package com.sidis.airportservice.SecurityTest;

import com.sidis.airportservice.Airport.AirportController;
import com.sidis.airportservice.Airport.infrastructure.security.JwtDecoderConfig;
import com.sidis.airportservice.Airport.infrastructure.security.AirportSecurityConfig;
import com.sidis.airportservice.Airport.application.AirportCsvService;
import com.sidis.airportservice.Airport.application.AirportQueryService;
import com.sidis.airportservice.Airport.application.AirportService;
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
 * WP4 (#58): o airport-service é um resource server. Valida o JWT localmente (assinatura, issuer,
 * audience e expiração) e autoriza por endpoint com os realm roles do Keycloak.
 */
@WebMvcTest(AirportController.class)
@Import({AirportSecurityConfig.class, AirportJwtSecurityTest.TestDecoder.class})
class AirportJwtSecurityTest {

    private static final String AUDIENCE = "airport-service";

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
    private AirportService airportService;
    @MockBean
    private AirportCsvService airportCsvService;
    @MockBean
    private AirportQueryService airportQueryService;

    @Test
    void shouldReturn401WithoutToken() throws Exception {
        mockMvc.perform(get("/api/airports/busiest")).andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn401WithExpiredToken() throws Exception {
        getWith("/api/airports/busiest", TestJwts.expired(AUDIENCE, "admin", "ADMIN")).andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn401WithWrongIssuer() throws Exception {
        getWith("/api/airports/busiest", TestJwts.withIssuer("http://evil.example/realms/aisafe", AUDIENCE, "admin", "ADMIN"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn401WhenTokenIsForAnotherAudience() throws Exception {
        getWith("/api/airports/busiest", TestJwts.token("some-other-service", "admin", "ADMIN")).andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn403WithWrongRole() throws Exception {
        getWith("/api/airports/busiest", TestJwts.token(AUDIENCE, "planner", "FLIGHT_PLANNER")).andExpect(status().isForbidden());
    }

    @Test
    void shouldReturn200WithRightRole() throws Exception {
        getWith("/api/airports/busiest", TestJwts.token(AUDIENCE, "user", "AUDITOR")).andExpect(status().isOk());
    }

    @Test
    void shouldReturn200ForAdmin() throws Exception {
        getWith("/api/airports/busiest", TestJwts.token(AUDIENCE, "admin", "ADMIN")).andExpect(status().isOk());
    }

    @Test
    void shouldReturn403WhenServiceTokenCallsUserOnlyEndpoint() throws Exception {
        getWith("/api/airports/busiest", TestJwts.token(AUDIENCE, "service-account-flight-service", "SERVICE"))
                .andExpect(status().isForbidden());
    }

    @Test
    void shouldAcceptServiceTokenOnInternalEndpoint() throws Exception {
        // chamado por outro serviço com o token de serviço (Client Credentials)
        getWith("/api/airports/OPO", TestJwts.token(AUDIENCE, "service-account-flight-service", "SERVICE"))
                .andExpect(status().isNotFound());
    }

    @Test
    void shouldRejectInternalEndpointWithoutServiceToken() throws Exception {
        mockMvc.perform(get("/api/airports/OPO")).andExpect(status().isUnauthorized());
    }

    private ResultActions getWith(String url, String token) throws Exception {
        return mockMvc.perform(get(url).header("Authorization", "Bearer " + token));
    }
}

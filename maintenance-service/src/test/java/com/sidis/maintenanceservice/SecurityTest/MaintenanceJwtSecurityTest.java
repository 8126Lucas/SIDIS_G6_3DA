package com.sidis.maintenanceservice.SecurityTest;

import com.sidis.maintenanceservice.MaintenanceRecordController;
import com.sidis.maintenanceservice.infrastructure.client.AircraftClient;
import com.sidis.maintenanceservice.infrastructure.security.JwtDecoderConfig;
import com.sidis.maintenanceservice.infrastructure.security.MaintenanceSecurityConfig;
import com.sidis.maintenanceservice.application.AddMaintenanceRecordUseCase;
import com.sidis.maintenanceservice.application.AddMaintenanceTemplateUseCase;
import com.sidis.maintenanceservice.application.MaintenanceAlertService;
import com.sidis.maintenanceservice.application.MaintenanceRecordProgressService;
import com.sidis.maintenanceservice.application.MaintenanceRecordSearchService;
import com.sidis.maintenanceservice.application.MaintenanceReportService;
import com.sidis.maintenanceservice.application.MaintenanceTemplateSearchService;
import com.sidis.maintenanceservice.application.PartsInventoryService;
import com.sidis.maintenanceservice.infrastructure.client.AircraftRestClientService;
import com.sidis.maintenanceservice.infrastructure.client.PeerForwarder;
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
 * WP4 (#58): o maintenance-service é um resource server. Valida o JWT localmente (assinatura, issuer,
 * audience e expiração) e autoriza por endpoint com os realm roles do Keycloak.
 */
@WebMvcTest(MaintenanceRecordController.class)
@Import({MaintenanceSecurityConfig.class, MaintenanceJwtSecurityTest.TestDecoder.class})
class MaintenanceJwtSecurityTest {

    private static final String AUDIENCE = "maintenance-service";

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
    private AddMaintenanceTemplateUseCase addMaintenanceTemplateUseCase;
    @MockBean
    private AddMaintenanceRecordUseCase addMaintenanceRecordUseCase;
    @MockBean
    private AircraftClient aircraftClient;
    @MockBean
    private MaintenanceTemplateSearchService maintenanceTemplateSearchService;
    @MockBean
    private MaintenanceRecordProgressService maintenanceRecordProgressService;
    @MockBean
    private MaintenanceReportService maintenanceReportService;
    @MockBean
    private MaintenanceAlertService maintenanceAlertService;
    @MockBean
    private MaintenanceRecordSearchService maintenanceRecordSearchService;
    @MockBean
    private PartsInventoryService partsInventoryService;
    @MockBean
    private PeerForwarder peerForwarder;

    @Test
    void shouldReturn401WithoutToken() throws Exception {
        mockMvc.perform(get("/api/maintenance/ongoing")).andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn401WithExpiredToken() throws Exception {
        getWith("/api/maintenance/ongoing", TestJwts.expired(AUDIENCE, "admin", "ADMIN")).andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn401WithWrongIssuer() throws Exception {
        getWith("/api/maintenance/ongoing", TestJwts.withIssuer("http://evil.example/realms/aisafe", AUDIENCE, "admin", "ADMIN"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn401WhenTokenIsForAnotherAudience() throws Exception {
        getWith("/api/maintenance/ongoing", TestJwts.token("some-other-service", "admin", "ADMIN")).andExpect(status().isUnauthorized());
    }

    @Test
    void shouldReturn403WithWrongRole() throws Exception {
        getWith("/api/maintenance/ongoing", TestJwts.token(AUDIENCE, "planner", "FLIGHT_PLANNER")).andExpect(status().isForbidden());
    }

    @Test
    void shouldReturn200WithRightRole() throws Exception {
        getWith("/api/maintenance/ongoing", TestJwts.token(AUDIENCE, "user", "MAINTENANCE_ENGINEER")).andExpect(status().isOk());
    }

    @Test
    void shouldReturn200ForAdmin() throws Exception {
        getWith("/api/maintenance/ongoing", TestJwts.token(AUDIENCE, "admin", "ADMIN")).andExpect(status().isOk());
    }

    @Test
    void shouldReturn403WhenServiceTokenCallsUserOnlyEndpoint() throws Exception {
        getWith("/api/maintenance/ongoing", TestJwts.token(AUDIENCE, "service-account-aircraft-service", "SERVICE"))
                .andExpect(status().isForbidden());
    }

    private ResultActions getWith(String url, String token) throws Exception {
        return mockMvc.perform(get(url).header("Authorization", "Bearer " + token));
    }
}

package com.sidis.maintenanceservice.infrastructure.health;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.actuate.autoconfigure.amqp.RabbitHealthContributorAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.availability.AvailabilityHealthContributorAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.availability.AvailabilityProbesAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.endpoint.EndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.endpoint.web.WebEndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.health.HealthContributorAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.health.HealthEndpointAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.jdbc.DataSourceHealthContributorAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.web.server.ManagementContextAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.web.servlet.ServletManagementContextAutoConfiguration;
import org.springframework.boot.actuate.health.HealthEndpointGroup;
import org.springframework.boot.actuate.health.HealthEndpointGroups;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration;
import org.springframework.boot.autoconfigure.availability.ApplicationAvailabilityAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ticket #61: com o broker parado, a readiness passa a DOWN e a liveness fica UP.
 *
 * <p>Usa os health groups reais do serviço (application.properties) e a base de dados do perfil test
 * (localhost:5432, a mesma do job java-tests do CI). O broker aponta para a porta 1, onde nada escuta,
 * o que equivale a um RabbitMQ parado. Só são carregadas as auto-configurações do Actuator, da
 * DataSource e do RabbitMQ: o resto do serviço (JPA, Redis, Eureka, segurança) não interessa aqui.</p>
 */
@SpringBootTest(classes = HealthProbesTest.HealthTestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "spring.rabbitmq.addresses=localhost:1")
@ActiveProfiles("test")
class HealthProbesTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @Autowired
    private HealthEndpointGroups groups;

    @Test
    void livenessDependsOnNothingExternal() {
        HealthEndpointGroup liveness = groups.get("liveness");
        assertTrue(liveness.isMember("livenessState"));
        assertFalse(liveness.isMember("db"), "a liveness não pode depender da base de dados");
        assertFalse(liveness.isMember("rabbit"), "a liveness não pode depender do broker");
    }

    @Test
    void readinessDependsOnTheDatabaseAndTheBroker() {
        HealthEndpointGroup readiness = groups.get("readiness");
        assertTrue(readiness.isMember("readinessState"));
        assertTrue(readiness.isMember("db"));
        assertTrue(readiness.isMember("rabbit"));
    }

    @Test
    void brokerDownTakesReadinessDownAndKeepsLivenessUp() throws Exception {
        HttpResponse<String> liveness = get("/actuator/health/liveness");
        assertEquals(200, liveness.statusCode(), liveness.body());
        assertEquals("UP", JSON.readTree(liveness.body()).path("status").asText());

        HttpResponse<String> readiness = get("/actuator/health/readiness");
        JsonNode body = JSON.readTree(readiness.body());
        assertEquals(503, readiness.statusCode(), readiness.body());
        assertEquals("DOWN", body.path("status").asText());
        assertEquals("DOWN", body.path("components").path("rabbit").path("status").asText(), readiness.body());
        // a base de dados está UP: a readiness caiu só por causa do broker
        assertEquals("UP", body.path("components").path("db").path("status").asText(), readiness.body());
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @SpringBootConfiguration
    @ImportAutoConfiguration({
            PropertyPlaceholderAutoConfiguration.class,
            SslAutoConfiguration.class,
            JacksonAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class,
            ServletWebServerFactoryAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            DataSourceAutoConfiguration.class,
            RabbitAutoConfiguration.class,
            ApplicationAvailabilityAutoConfiguration.class,
            EndpointAutoConfiguration.class,
            WebEndpointAutoConfiguration.class,
            HealthContributorAutoConfiguration.class,
            HealthEndpointAutoConfiguration.class,
            AvailabilityHealthContributorAutoConfiguration.class,
            AvailabilityProbesAutoConfiguration.class,
            DataSourceHealthContributorAutoConfiguration.class,
            RabbitHealthContributorAutoConfiguration.class,
            ManagementContextAutoConfiguration.class,
            ServletManagementContextAutoConfiguration.class})
    static class HealthTestApp {
    }
}

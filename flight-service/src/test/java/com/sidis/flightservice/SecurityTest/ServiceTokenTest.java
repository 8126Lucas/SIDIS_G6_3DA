package com.sidis.flightservice.SecurityTest;

import com.sidis.flightservice.Flight.infrastructure.security.ServiceTokenInterceptor;
import com.sidis.flightservice.Flight.infrastructure.security.ServiceTokenProvider;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * WP4 (#58): as chamadas internas Flight → Airport/Route levam um token de serviço obtido no
 * Keycloak por Client Credentials. Um HttpServer local faz de endpoint de token do Keycloak.
 */
class ServiceTokenTest {

    private HttpServer keycloak;
    private final AtomicInteger tokenRequests = new AtomicInteger();
    private final List<String> requestBodies = new CopyOnWriteArrayList<>();
    private final List<String> authorizationHeaders = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startFakeKeycloak() throws Exception {
        keycloak = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        keycloak.createContext("/realms/aisafe/protocol/openid-connect/token", exchange -> {
            tokenRequests.incrementAndGet();
            requestBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            authorizationHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] body = """
                    {"access_token":"service-token-123","token_type":"Bearer","expires_in":300}"""
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        keycloak.start();
    }

    @AfterEach
    void stopFakeKeycloak() {
        keycloak.stop(0);
    }

    private ServiceTokenProvider provider() {
        String tokenUri = "http://127.0.0.1:" + keycloak.getAddress().getPort()
                + "/realms/aisafe/protocol/openid-connect/token";
        return new ServiceTokenProvider(tokenUri, "flight-service", "flight-secret");
    }

    @Test
    void shouldRequestTokenWithClientCredentialsAndCacheIt() {
        ServiceTokenProvider tokens = provider();

        assertEquals("service-token-123", tokens.token());
        assertEquals("service-token-123", tokens.token());

        assertEquals(1, tokenRequests.get(), "the token must be cached until it expires");
        assertTrue(requestBodies.get(0).contains("grant_type=client_credentials"), requestBodies.get(0));
        String expectedBasic = "Basic " + Base64.getEncoder()
                .encodeToString("flight-service:flight-secret".getBytes(StandardCharsets.UTF_8));
        assertEquals(expectedBasic, authorizationHeaders.get(0), "confidential client authenticates with its secret");
    }

    @Test
    void shouldAddServiceTokenToInternalCalls() {
        RestClient.Builder builder = RestClient.builder().requestInterceptor(new ServiceTokenInterceptor(provider()));
        MockRestServiceServer airportService = MockRestServiceServer.bindTo(builder).build();
        airportService.expect(requestTo("http://airport-service/api/airports/OPO"))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer service-token-123"))
                .andRespond(withSuccess());

        builder.build().get().uri("http://airport-service/api/airports/OPO").retrieve().toBodilessEntity();

        airportService.verify();
    }

    @Test
    void shouldKeepAuthorizationAlreadyPresent() {
        RestClient.Builder builder = RestClient.builder().requestInterceptor(new ServiceTokenInterceptor(provider()));
        MockRestServiceServer peer = MockRestServiceServer.bindTo(builder).build();
        peer.expect(requestTo("http://10.0.0.2:8112/api/flights"))
                .andExpect(header(HttpHeaders.AUTHORIZATION, "Bearer user-token"))
                .andRespond(withSuccess());

        builder.build().get().uri("http://10.0.0.2:8112/api/flights")
                .header(HttpHeaders.AUTHORIZATION, "Bearer user-token")
                .retrieve().toBodilessEntity();

        peer.verify();
        assertEquals(0, tokenRequests.get(), "no service token is needed when forwarding the user's token");
    }
}

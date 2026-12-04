package com.sidis.maintenanceservice.support;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Obtém tokens de utilizador no Keycloak (realm aisafe, client público aisafe-web, password grant)
 * para os testes E2E. Utilizadores seed: admin, planner, engineer, auditor; a password de cada um
 * vem da variável AISAFE_<USER>_PASSWORD (ver .env.example). KEYCLOAK_TOKEN_URL muda o endpoint.
 */
public final class KeycloakLogin {
    private static final String TOKEN_URL = System.getenv().getOrDefault("KEYCLOAK_TOKEN_URL",
            "http://localhost:8180/realms/aisafe/protocol/openid-connect/token");
    private static final String CLIENT_ID = System.getenv().getOrDefault("KEYCLOAK_CLIENT_ID", "aisafe-web");

    private KeycloakLogin() {
    }

    public static HttpResponse<String> passwordGrant(HttpClient client, String username) throws Exception {
        String variable = "AISAFE_" + username.toUpperCase(Locale.ROOT) + "_PASSWORD";
        String password = System.getenv(variable);
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("Define " + variable + " (see .env.example) to run the E2E tests");
        }
        String form = "grant_type=password&client_id=" + encode(CLIENT_ID)
                + "&username=" + encode(username) + "&password=" + encode(password);
        return client.send(HttpRequest.newBuilder(URI.create(TOKEN_URL))
                        .timeout(Duration.ofSeconds(30))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    public static String accessToken(HttpClient client, String username) throws Exception {
        HttpResponse<String> response = passwordGrant(client, username);
        assertEquals(200, response.statusCode(), "Keycloak login failed for " + username + ": " + response.body());
        String token = GatewayHttpTest.JSON.readTree(response.body()).path("access_token").asText();
        assertFalse(token.isBlank(), "Keycloak must return an access_token for " + username);
        return token;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}

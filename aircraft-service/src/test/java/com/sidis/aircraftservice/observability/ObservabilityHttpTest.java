package com.sidis.aircraftservice.observability;

import com.fasterxml.jackson.databind.JsonNode;
import com.sidis.aircraftservice.support.GatewayHttpTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Ticket #60, E2E com o sistema real: um pedido que passa pelo gateway, pelo aircraft-service e, por gRPC,
 * pelo route-service aparece como um só trace no Jaeger, e a pesquisa desse trace_id no Loki devolve logs
 * dos três serviços.
 *
 * <p>Precisa do Jaeger e do Loki a correr (o job java-tests do CI arranca-os); sem JAEGER_QUERY_URL e
 * LOKI_URL o teste é ignorado, para os outros testes E2E continuarem a correr sem a stack de observabilidade.</p>
 */
class ObservabilityHttpTest extends GatewayHttpTest {

    private static final String GATEWAY = "APIgateway";
    private static final String AIRCRAFT = "aircraft-service";
    private static final String ROUTE = "route-service";
    private static final Duration WAIT = Duration.ofSeconds(45);

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private String jaegerUrl;
    private String lokiUrl;

    @BeforeEach
    void observabilityStack() {
        jaegerUrl = System.getenv("JAEGER_QUERY_URL");
        lokiUrl = System.getenv("LOKI_URL");
        assumeTrue(jaegerUrl != null && lokiUrl != null,
                "JAEGER_QUERY_URL e LOKI_URL não definidas: stack de observabilidade não está a correr");
    }

    @Test
    void gatewayAircraftAndRouteShareOneTraceInJaegerAndLoki() throws Exception {
        String registration = anyAircraft();
        String traceId = UUID.randomUUID().toString().replace("-", "");
        Instant start = Instant.now().minusSeconds(60);

        var response = request("GET", "/api/hangar/aircraft/" + registration + "/compatible-routes", null,
                "application/json", Map.of("traceparent", "00-" + traceId + "-00f067aa0ba902b7-01"));
        assertEquals(200, response.statusCode(), response.body());

        // Jaeger: um só trace com spans dos três serviços, incluindo a chamada gRPC aircraft -> route
        Set<String> traced = waitFor(() -> servicesInJaeger(traceId), s -> s.containsAll(Set.of(GATEWAY, AIRCRAFT, ROUTE)));
        assertTrue(traced.containsAll(Set.of(GATEWAY, AIRCRAFT, ROUTE)), "serviços no trace " + traceId + ": " + traced);

        // Loki: a query pelo trace_id devolve logs de pelo menos 3 serviços
        Set<String> logged = waitFor(() -> servicesInLoki(traceId, start), s -> s.size() >= 3);
        assertTrue(logged.size() >= 3, "serviços com logs do trace " + traceId + ": " + logged);
    }

    /** RGPD: um JWT na query string chega aos serviços, mas nunca aos spans no Jaeger nem aos logs no Loki. */
    @Test
    void credentialsInTheRequestNeverReachJaegerOrLoki() throws Exception {
        // JWT falso montado em runtime, para o gitleaks (secret-scan do CI) não o tomar por um token real
        String leakedJwt = String.join(".", "eyJhbGciOiJub25lIn0", "eyJzdWIiOiJlMmUtcHJpdmFjeSJ9", "c2lnbmF0dXJlLWUyZQ");
        String traceId = UUID.randomUUID().toString().replace("-", "");
        Instant start = Instant.now().minusSeconds(60);
        authenticate("admin");

        var response = request("GET", "/api/hangar/aircraft?access_token=" + leakedJwt, null,
                "application/json", Map.of("traceparent", "00-" + traceId + "-00f067aa0ba902b7-01"));
        assertEquals(200, response.statusCode(), response.body());

        Set<String> traced = waitFor(() -> servicesInJaeger(traceId), s -> s.containsAll(Set.of(GATEWAY, AIRCRAFT)));
        assertTrue(traced.containsAll(Set.of(GATEWAY, AIRCRAFT)), "serviços no trace " + traceId + ": " + traced);
        String trace = getJson(jaegerUrl + "/api/traces/" + traceId).toString();
        assertFalse(trace.contains(leakedJwt), "o JWT da query string ficou num span do Jaeger");
        assertFalse(trace.toLowerCase().contains("authorization"), "um header Authorization ficou num span do Jaeger");

        waitFor(() -> servicesInLoki(traceId, start), s -> s.containsAll(Set.of(GATEWAY, AIRCRAFT)));
        String logs = lokiQuery(traceId, start).toString();
        assertTrue(logs.contains(AIRCRAFT), "o Loki não devolveu os logs do pedido");
        assertFalse(logs.contains(leakedJwt), "o JWT da query string ficou num log do Loki");
    }

    private String anyAircraft() throws Exception {
        authenticate("admin");
        JsonNode aircraft = get("/api/hangar/aircraft");
        assertFalse(aircraft.isEmpty(), "requer os aviões do Bootstrap");
        return aircraft.get(0).path("registrationNumber").asText();
    }

    private Set<String> servicesInJaeger(String traceId) {
        Set<String> services = new HashSet<>();
        JsonNode body = getJson(jaegerUrl + "/api/traces/" + traceId);
        for (JsonNode trace : body.path("data")) {
            Map<String, String> processes = new HashMap<>();
            trace.path("processes").properties()
                    .forEach(p -> processes.put(p.getKey(), p.getValue().path("serviceName").asText()));
            for (JsonNode span : trace.path("spans")) {
                services.add(processes.get(span.path("processID").asText()));
            }
        }
        return services;
    }

    private JsonNode lokiQuery(String traceId, Instant start) {
        String query = "{service_name=~\".+\"} | trace_id=\"" + traceId + "\"";
        return getJson(lokiUrl + "/loki/api/v1/query_range?limit=200&start=" + start.getEpochSecond() + "000000000"
                + "&query=" + URLEncoder.encode(query, StandardCharsets.UTF_8));
    }

    private Set<String> servicesInLoki(String traceId, Instant start) {
        Set<String> services = new HashSet<>();
        for (JsonNode stream : lokiQuery(traceId, start).path("data").path("result")) {
            services.add(stream.path("stream").path("service_name").asText());
        }
        return services;
    }

    private JsonNode getJson(String url) {
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? JSON.readTree(response.body()) : JSON.createObjectNode();
        } catch (Exception e) {
            return JSON.createObjectNode();
        }
    }

    /** Os spans e os logs são exportados em lote (até alguns segundos depois do pedido). */
    private static Set<String> waitFor(Supplier<Set<String>> probe, java.util.function.Predicate<Set<String>> done)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(WAIT);
        Set<String> last = Set.of();
        while (Instant.now().isBefore(deadline)) {
            last = probe.get();
            if (done.test(last)) {
                return last;
            }
            Thread.sleep(1000);
        }
        return last;
    }
}

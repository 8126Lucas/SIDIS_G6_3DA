package com.sidis.flightservice.observability;

import com.fasterxml.jackson.databind.JsonNode;
import com.sidis.flightservice.support.GatewayHttpTest;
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
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Ticket #60, E2E com o sistema real: os logs de uma SFO (saga "Schedule Flight Operation") podem ser
 * encontrados no Loki pelo {@code sagaId}, que os participantes da saga põem no MDC, e a compensação pelo
 * curfew R0 aparece no Jaeger como um só trace.
 *
 * <p>Uma SFO de sucesso passa por route-service (T2a), airport-service (T2b) e aircraft-service (T3); a
 * query {@code {service_name=~".+"} | sagaId="<id>"} tem de devolver logs desses 3 serviços.</p>
 *
 * <p>O teste cria o seu próprio avião (os do Bootstrap não estão prontos para voar) e escolhe uma rota
 * ativa e uma hora de partida dentro do horário e da certificação do aeroporto de origem. Precisa do Jaeger
 * e do Loki (job java-tests do CI); sem JAEGER_QUERY_URL e LOKI_URL é ignorado.</p>
 */
class SfoSagaObservabilityHttpTest extends GatewayHttpTest {

    private static final Duration WAIT = Duration.ofSeconds(45);
    private static final Set<String> PARTICIPANTS = Set.of("route-service", "airport-service", "aircraft-service");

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
    void lokiQueryBySagaIdReturnsLogsOfTheThreeParticipants() throws Exception {
        Instant start = Instant.now().minusSeconds(60);
        Sfo sfo = successfulSfoRequest();

        authenticateAs("planner");
        JsonNode started = expect(202, request("POST", "/api/v3/flights", sfo.body()));
        String sagaId = started.path("sagaId").asText();
        assertEquals("COMPLETED", waitForEnd(sagaId), "a SFO " + sagaId + " devia terminar com sucesso");

        Set<String> logged = waitFor(() -> servicesInLokiForSaga(sagaId, start), s -> s.containsAll(PARTICIPANTS));
        assertTrue(logged.containsAll(PARTICIPANTS), "serviços com logs da saga " + sagaId + ": " + logged);
    }

    /**
     * Variante do grupo: uma SFO que parte depois do fecho do aeroporto de origem é rejeitada pelo curfew R0
     * em T2 (airport-service) e compensada (voo REJECTED). Todo o caminho, do gateway à compensação, é um só
     * trace no Jaeger; o trace é encontrado a partir do trace_id dos logs da saga no Loki.
     */
    @Test
    void curfewCompensationIsOneTraceInJaeger() throws Exception {
        Instant start = Instant.now().minusSeconds(60);
        Sfo sfo = successfulSfoRequest();
        assumeTrue(sfo.closes().isBefore(LocalTime.of(23, 0)), "o aeroporto de origem não fecha antes das 23:00");
        LocalDateTime afterClosing = sfo.departure().toLocalDate().atTime(sfo.closes().plusMinutes(30));
        Sfo curfew = new Sfo(sfo.routeId(), sfo.aircraft(), afterClosing, afterClosing.plusHours(1), sfo.closes());

        authenticateAs("planner");
        String sagaId = expect(202, request("POST", "/api/v3/flights", curfew.body())).path("sagaId").asText();
        assertEquals("REJECTED CURFEW", waitForEnd(sagaId), "a SFO " + sagaId + " devia ser rejeitada pelo curfew");

        // Loki -> trace_id -> Jaeger (o mesmo caminho que o link do Grafana)
        Set<String> traceIds = waitFor(() -> traceIdsInLokiForSaga(sagaId, start), s -> !s.isEmpty());
        assertEquals(1, traceIds.size(), "os logs da saga " + sagaId + " deviam ter um só trace_id: " + traceIds);
        String traceId = traceIds.iterator().next();

        Set<String> required = Set.of("APIgateway", "flight-service", "route-service", "airport-service");
        Set<String> services = waitFor(() -> servicesInJaeger(traceId), s -> s.containsAll(required));
        assertTrue(services.containsAll(required), "serviços no trace " + traceId + ": " + services);
        // os spans chegam em lotes: esperar também pelos últimos (a resposta recebida pelo orquestrador)
        Set<String> operations = waitFor(() -> operationsInJaeger(traceId),
                s -> s.contains("sfo.replies/reply.airport.slot-rejected send")
                        && s.contains("flight-service.sfo.replies receive"));
        assertTrue(operations.contains("sfo.replies/reply.airport.slot-rejected send"),
                "falta a rejeição do slot (T2b) no trace " + traceId + ": " + operations);
        assertTrue(operations.contains("flight-service.sfo.replies receive"),
                "falta a receção da rejeição pelo orquestrador no trace " + traceId + ": " + operations);
    }

    // ---------------------------------------------------------------------------------------------
    // Dados da SFO
    // ---------------------------------------------------------------------------------------------

    /** Pedido de uma SFO que passa as regras de T2a (rota ativa), T2b (curfew, certificação) e T3 (avião). */
    private Sfo successfulSfoRequest() throws Exception {
        String aircraft = createAvailableAircraft();
        authenticateAs("planner");
        for (JsonNode route : get("/api/routes")) {
            if (!"ACTIVE".equals(route.path("status").asText())
                    || route.path("routeRequirements").path("requiredRange").asDouble() > 6150
                    || route.path("routeRequirements").path("requiredCapacity").asInt() > 180) {
                continue;
            }
            JsonNode origin = get("/api/airports/" + route.path("originIataCode").asText());
            LocalDateTime departure = departureAllowedAt(origin);
            if (departure != null) {
                return new Sfo(route.path("routeId").asLong(), aircraft, departure, departure.plusHours(1),
                        closingTime(origin));
            }
        }
        fail("nenhuma rota ativa com aeroporto de origem operacional e certificado (dados do Bootstrap)");
        return null;
    }

    /**
     * Uma hora de partida aceite pelo airport-service: dentro do horário de operação ("HH:mm-HH:mm") e num dia
     * coberto por uma certificação. Os minutos e segundos são aleatórios para o slot não estar ocupado.
     */
    private static LocalTime closingTime(JsonNode airport) {
        return LocalTime.parse(airport.path("operationalHours").asText("00:00-23:59").split("-")[1].trim());
    }

    private static LocalDateTime departureAllowedAt(JsonNode airport) {
        if (!"OPERATIONAL".equals(airport.path("status").asText())) {
            return null;
        }
        String[] hours = airport.path("operationalHours").asText("00:00-23:59").split("-");
        LocalTime opens = LocalTime.parse(hours[0].trim());
        LocalTime closes = LocalTime.parse(hours[1].trim());
        if (!closes.isAfter(opens.plusHours(2))) {
            return null;
        }
        for (JsonNode certification : airport.path("certifications")) {
            if (certification.path("startsAt").isTextual() && certification.path("expiresAt").isTextual()) {
                LocalDate from = LocalDate.parse(certification.path("startsAt").asText());
                LocalDate to = LocalDate.parse(certification.path("expiresAt").asText());
                // de preferência daqui a 3 dias; se a certificação já não cobre esse dia, um dia dentro dela
                LocalDate soon = LocalDate.now().plusDays(3);
                LocalDate day = !soon.isBefore(from) && !soon.isAfter(to) ? soon
                        : !to.isBefore(from.plusDays(2)) ? from.plusDays(1) : null;
                if (day != null) {
                    ThreadLocalRandom random = ThreadLocalRandom.current();
                    LocalTime time = opens.plusHours(1)
                            .plusMinutes(random.nextInt(60)).withSecond(random.nextInt(60));
                    return day.atTime(time);
                }
            }
        }
        return null;
    }

    /** Modelo e avião novos (disponível e sem certificações), prontos para o passo T3 da SFO. */
    private String createAvailableAircraft() throws Exception {
        String model = "SFO-OBS-" + UUID.randomUUID();
        authenticateAs("admin");
        expect(201, request("POST", "/api/catalog/model", Map.of(
                "modelName", model, "manufacturer", "Airbus",
                "modelImage", java.util.List.of("https://example.com/a320.jpg"),
                "specs", Map.of("fuelCapacityLiters", 24210.0, "maximumRangeKm", 6150.0,
                        "cruisingSpeedKph", 828.0, "standardSeatingCapacity", 180))));
        // o flight-service guarda a matrícula em 10 caracteres (AircraftReference)
        String registration = "S" + UUID.randomUUID().toString().replace("-", "").substring(0, 9).toUpperCase();
        authenticateAs("planner");
        expect(201, request("POST", "/api/hangar/aircraft", Map.of(
                "registrationNumber", registration, "modelName", model, "manufacturingDate", "2020-01-01",
                "totalOperationalHours", 1000.0, "totalFlightHours", 800.0, "availability", "AVAILABLE")));
        return registration;
    }

    private record Sfo(long routeId, String aircraft, LocalDateTime departure, LocalDateTime arrival,
                       LocalTime closes) {
        Map<String, Object> body() {
            return Map.of("routeId", routeId, "aircraftRegistrationNumber", aircraft,
                    "scheduledDeparture", departure.toString(), "scheduledArrival", arrival.toString());
        }
    }

    /** Espera que a saga chegue a um estado final e devolve-o. */
    private String waitForEnd(String sagaId) throws Exception {
        Instant deadline = Instant.now().plus(WAIT);
        String state = "";
        while (Instant.now().isBefore(deadline)) {
            JsonNode saga = get("/api/v3/flights/sagas/" + sagaId);
            state = saga.path("state").asText();
            if (state.equals("COMPLETED") || state.equals("REJECTED")) {
                return state + (saga.path("failureReason").isTextual() ? " " + saga.path("failureReason").asText() : "");
            }
            Thread.sleep(500);
        }
        return state;
    }

    // ---------------------------------------------------------------------------------------------
    // Loki
    // ---------------------------------------------------------------------------------------------

    private Set<String> servicesInLokiForSaga(String sagaId, Instant start) {
        String query = "{service_name=~\".+\"} | sagaId=\"" + sagaId + "\"";
        Set<String> services = new HashSet<>();
        JsonNode body = getJson(lokiUrl + "/loki/api/v1/query_range?limit=200&start=" + start.getEpochSecond()
                + "000000000&query=" + URLEncoder.encode(query, StandardCharsets.UTF_8));
        for (JsonNode stream : body.path("data").path("result")) {
            services.add(stream.path("stream").path("service_name").asText());
        }
        return services;
    }

    private Set<String> traceIdsInLokiForSaga(String sagaId, Instant start) {
        String query = "{service_name=~\".+\"} | sagaId=\"" + sagaId + "\"";
        Set<String> traceIds = new HashSet<>();
        JsonNode body = getJson(lokiUrl + "/loki/api/v1/query_range?limit=200&start=" + start.getEpochSecond()
                + "000000000&query=" + URLEncoder.encode(query, StandardCharsets.UTF_8));
        for (JsonNode stream : body.path("data").path("result")) {
            if (stream.path("stream").path("trace_id").isTextual()) {
                traceIds.add(stream.path("stream").path("trace_id").asText());
            }
        }
        return traceIds;
    }

    // ---------------------------------------------------------------------------------------------
    // Jaeger
    // ---------------------------------------------------------------------------------------------

    private Set<String> servicesInJaeger(String traceId) {
        Set<String> services = new HashSet<>();
        for (JsonNode trace : getJson(jaegerUrl + "/api/traces/" + traceId).path("data")) {
            JsonNode processes = trace.path("processes");
            for (JsonNode span : trace.path("spans")) {
                services.add(processes.path(span.path("processID").asText()).path("serviceName").asText());
            }
        }
        return services;
    }

    private Set<String> operationsInJaeger(String traceId) {
        Set<String> operations = new HashSet<>();
        for (JsonNode trace : getJson(jaegerUrl + "/api/traces/" + traceId).path("data")) {
            for (JsonNode span : trace.path("spans")) {
                operations.add(span.path("operationName").asText());
            }
        }
        return operations;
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

    /** Os logs são exportados em lote (até alguns segundos depois do pedido). */
    private static Set<String> waitFor(Supplier<Set<String>> probe, Predicate<Set<String>> done)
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

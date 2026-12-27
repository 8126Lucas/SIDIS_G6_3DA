package com.sidis.flightservice.contract;

import au.com.dius.pact.consumer.MockServer;
import au.com.dius.pact.consumer.dsl.PactDslJsonBody;
import au.com.dius.pact.consumer.dsl.PactDslWithProvider;
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt;
import au.com.dius.pact.consumer.junit5.PactTestFor;
import au.com.dius.pact.core.model.PactSpecVersion;
import au.com.dius.pact.core.model.RequestResponsePact;
import au.com.dius.pact.core.model.annotations.Pact;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.sidis.flightservice.Flight.infrastructure.client.AirportRestClientService;
import com.sidis.flightservice.Flight.infrastructure.client.RouteRestClientService;
import com.sidis.flightservice.Flight.infrastructure.client.route.RouteHistoryDTO;
import com.sidis.flightservice.Flight.infrastructure.client.route.RouteStatus;
import com.sidis.flightservice.Flight.infrastructure.client.route.UpdateRouteRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.support.HttpRequestWrapper;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.net.URI;
import java.net.http.HttpClient;
import java.time.LocalDate;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Pactos HTTP: Flight Operations (consumidor) com Airports e Routes (fornecedores). */
@ExtendWith(PactConsumerTestExt.class)
class AirportsAndRoutesConsumerPactTest {

    static {
        System.setProperty("pact.rootDir", "../contracts/pacts");
    }

    private static final String CONSUMER = "flight-service";
    private static final String DATE = "\\d{4}-\\d{2}-\\d{2}";

    @Pact(consumer = CONSUMER, provider = "airport-service")
    RequestResponsePact airport(PactDslWithProvider builder) {
        var body = new PactDslJsonBody()
                .stringValue("iataCode", "OPO")
                .stringValue("status", "OPERATIONAL");
        return builder.given("airport OPO is operational")
                .uponReceiving("a request for airport OPO")
                .path("/api/airports/OPO").method("GET")
                .willRespondWith().status(200).body(body)
                .toPact();
    }

    @Pact(consumer = CONSUMER, provider = "route-service")
    RequestResponsePact route(PactDslWithProvider builder) {
        var body = new PactDslJsonBody()
                .integerType("routeId", 10)
                .stringType("routeName", "OPO-LIS")
                .stringValue("status", "ACTIVE")
                .stringType("originIataCode", "OPO")
                .stringType("destinationIataCode", "LIS")
                .decimalType("estimatedFlightTimeHours", 1.0)
                .decimalType("distanceKm", 300.0);
        body.object("routeRequirements")
                .decimalType("requiredRange", 500.0)
                .integerType("requiredCapacity", 100)
                .closeObject();
        body.object("routeHistory")
                .stringMatcher("routeBegin", DATE, "2026-01-01")
                .nullValue("routeFinish")
                .integerType("routeUsage", 3)
                .closeObject();
        return builder.given("route 10 is active")
                .uponReceiving("a request for route 10")
                .path("/api/routes/10").method("GET")
                .willRespondWith().status(200).body(body)
                .toPact();
    }

    @Pact(consumer = CONSUMER, provider = "route-service")
    RequestResponsePact routeUpdate(PactDslWithProvider builder) {
        var request = new PactDslJsonBody()
                .stringType("destinationIataCode", "LIS")
                .decimalType("estimatedFlightTimeHours", 1.0)
                .stringValue("status", "ACTIVE");
        request.object("history")
                .stringMatcher("routeBegin", DATE, "2026-01-01")
                .nullValue("routeFinish")
                .integerType("routeUsage", 4)
                .closeObject();
        return builder.given("route 10 is active")
                .uponReceiving("a usage update for route 10")
                .path("/api/routes/10").method("PATCH")
                .headers(Map.of("Content-Type", "application/json"))
                .body(request)
                .willRespondWith().status(200)
                .body(new PactDslJsonBody().integerType("routeId", 10))
                .toPact();
    }

    @Test
    @PactTestFor(providerName = "airport-service", pactMethod = "airport", pactVersion = PactSpecVersion.V3)
    void readsTheAirportStatus(MockServer server) {
        var airport = new AirportRestClientService(builder(server)).findAirportByIataCode("OPO");

        assertEquals("OPERATIONAL", airport.status());
    }

    @Test
    @PactTestFor(providerName = "route-service", pactMethod = "route", pactVersion = PactSpecVersion.V3)
    void readsTheRoute(MockServer server) {
        var route = new RouteRestClientService(builder(server)).findByRouteId(10L);

        assertEquals("ACTIVE", route.routeStatus());
        assertEquals("OPO", route.originAirportIata());
        assertEquals("LIS", route.destinationAirportIata());
        assertEquals(100, route.routeRequirementsDTO().requiredCapacity());
    }

    @Test
    @PactTestFor(providerName = "route-service", pactMethod = "routeUpdate", pactVersion = PactSpecVersion.V3)
    void updatesTheRouteUsage(MockServer server) {
        var history = new RouteHistoryDTO(LocalDate.of(2026, 1, 1), null, 4);

        var response = new RouteRestClientService(builder(server))
                .update(10L, new UpdateRouteRequest("LIS", 1.0, RouteStatus.ACTIVE, history));

        assertEquals(10L, response.routeId());
    }

    /** Builder como o de produção (datas ISO-8601), a apontar para o mock do Pact. */
    private static RestClient.Builder builder(MockServer server) {
        var target = URI.create(server.getUrl());
        var mapper = Jackson2ObjectMapperBuilder.json()
                .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .build();
        var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        return RestClient.builder()
                .requestFactory(new JdkClientHttpRequestFactory(http))
                .messageConverters(converters -> converters.add(0, new MappingJackson2HttpMessageConverter(mapper)))
                .requestInterceptor((request, body, execution) -> execution.execute(new HttpRequestWrapper(request) {
                    @Override
                    public URI getURI() {
                        return UriComponentsBuilder.fromUri(super.getURI())
                                .host(target.getHost()).port(target.getPort()).build(true).toUri();
                    }
                }, body));
    }
}

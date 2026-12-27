package com.sidis.flightservice.contract;

import com.sidis.flightservice.Flight.infrastructure.client.AircraftRestClientService;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** O flight-service lê a resposta HTTP do aircraft-service. A rota está nos testes Pact. */
class HttpConsumerContractTest {

    private final RestClient.Builder builder = RestClient.builder();
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();

    @Test
    void readsAircraftResponse() throws Exception {
        Contracts.assertMatches("http/aircraft.schema.json", Contracts.read("http/examples/aircraft.json"));
        server.expect(requestTo("http://aircraft-service/api/hangar/aircraft/CS-TQA"))
                .andRespond(withSuccess(Contracts.bytes("http/examples/aircraft.json"), MediaType.APPLICATION_JSON));

        var aircraft = new AircraftRestClientService(builder).findAircraftByRegistration("CS-TQA").orElseThrow();

        assertEquals("CS-TQA", aircraft.registrationNumber());
        assertEquals("A320", aircraft.modelName());
        assertEquals("AVAILABLE", aircraft.status());
        assertEquals(LocalDate.of(2020, 1, 1), aircraft.manufacturingDate());
        assertEquals(1200.0, aircraft.totalFlightHours());
        assertEquals(5000.0, aircraft.meanRange());
        assertEquals(List.of("GPS"), aircraft.features());
        server.verify();
    }
}

package com.sidis.flightservice.Saga;

import au.com.dius.pact.consumer.MessagePactBuilder;
import au.com.dius.pact.consumer.dsl.PactDslJsonBody;
import au.com.dius.pact.consumer.junit5.PactConsumerTestExt;
import au.com.dius.pact.consumer.junit5.PactTestFor;
import au.com.dius.pact.consumer.junit5.ProviderType;
import au.com.dius.pact.core.model.PactSpecVersion;
import au.com.dius.pact.core.model.annotations.Pact;
import au.com.dius.pact.core.model.messaging.MessagePact;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.extension.ExtendWith;
import com.sidis.flightservice.Flight.application.AircraftSearchService;
import com.sidis.flightservice.Flight.domain.Flight;
import com.sidis.flightservice.Flight.infrastructure.FlightRepository;
import com.sidis.flightservice.Flight.infrastructure.client.RouteRestClientService;
import com.sidis.flightservice.Flight.infrastructure.client.aircraft.AircraftClientDTO;
import com.sidis.flightservice.Flight.infrastructure.client.route.RouteResponse;
import com.sidis.flightservice.Saga.application.SfoSagaOrchestrator;
import com.sidis.flightservice.Saga.domain.SagaMessage;
import com.sidis.flightservice.Saga.domain.SagaMessageType;
import com.sidis.flightservice.Saga.domain.SagaState;
import com.sidis.flightservice.Saga.domain.SfoSagaInstance;
import com.sidis.flightservice.Saga.infrastructure.SfoSagaRepository;
import com.sidis.flightservice.Saga.infrastructure.messaging.SagaCommandPublisher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(PactConsumerTestExt.class)
class SfoRepliesConsumerPactTest {
    static {
        System.setProperty("pact.rootDir", "../contracts/pacts");
    }

    private final Jackson2JsonMessageConverter converter = new Jackson2JsonMessageConverter();
    private final SfoSagaRepository sagas = mock(SfoSagaRepository.class);
    private final FlightRepository flights = mock(FlightRepository.class);
    private final SagaCommandPublisher commands = mock(SagaCommandPublisher.class);
    private SfoSagaOrchestrator orchestrator;
    private SfoSagaInstance saga;
    private Flight flight;

    @BeforeEach
    void setUp() {
        converter.setAlwaysConvertToInferredType(true);
        RouteRestClientService routes = mock(RouteRestClientService.class);
        AircraftSearchService aircraft = mock(AircraftSearchService.class);
        when(routes.findByRouteId(10L)).thenReturn(new RouteResponse(10L, "OPO-LIS", "ACTIVE", "DIRECT",
                "OPO", "LIS", 1.0, 300.0, null, null));
        when(aircraft.spotAircraftInHangar("CS-TQA")).thenReturn(Optional.of(new AircraftClientDTO(
                "CS-TQA", "A320", "AVAILABLE", null, 0.0, 0.0, List.of(), null)));
        when(flights.saveAndFlush(any(Flight.class))).thenAnswer(invocation -> {
            flight = invocation.getArgument(0);
            ReflectionTestUtils.setField(flight, "flightId", 1L);
            return flight;
        });
        when(flights.findById(1L)).thenAnswer(invocation -> Optional.of(flight));

        orchestrator = new SfoSagaOrchestrator(sagas, flights, commands,
                mock(ApplicationEventPublisher.class), routes, aircraft);
        saga = orchestrator.start(10L, "CS-TQA", LocalDateTime.of(2027, 1, 2, 10, 0),
                LocalDateTime.of(2027, 1, 2, 11, 0), "planner");
        when(sagas.findById(saga.getSagaId())).thenReturn(Optional.of(saga));
        orchestrator.handleReply(reply(SagaMessageType.ROUTE_VALIDATED));
        orchestrator.handleReply(reply(SagaMessageType.SLOT_RESERVED));
    }

    @Pact(consumer = "flight-service", provider = "aircraft-service")
    MessagePact reserved(MessagePactBuilder builder) {
        var body = envelope("AIRCRAFT_RESERVED");
        body.object("payload")
                .closeObject();
        return builder.expectsToReceive("aircraft reserved reply").withContent(body).toPact();
    }

    @Pact(consumer = "flight-service", provider = "aircraft-service")
    MessagePact unavailable(MessagePactBuilder builder) {
        var body = envelope("AIRCRAFT_REJECTED");
        body.object("payload")
                .stringValue("reason", "AIRCRAFT_UNAVAILABLE")
                .closeObject();
        return builder.expectsToReceive("aircraft unavailable reply").withContent(body).toPact();
    }

    @Pact(consumer = "flight-service", provider = "aircraft-service")
    MessagePact turnaround(MessagePactBuilder builder) {
        var body = envelope("AIRCRAFT_REJECTED");
        body.object("payload")
                .stringValue("reason", "TURNAROUND")
                .closeObject();
        return builder.expectsToReceive("aircraft turnaround reply").withContent(body).toPact();
    }

    @Test
    @PactTestFor(providerName = "aircraft-service", pactMethod = "reserved",
            providerType = ProviderType.ASYNCH, pactVersion = PactSpecVersion.V3)
    void reservedCompletesTheSaga(List<au.com.dius.pact.core.model.messaging.Message> messages) throws Exception {
        orchestrator.handleReply(received(messages.get(0).contentsAsBytes()));

        assertEquals(SagaState.COMPLETED, saga.getState());
    }

    @Test
    @PactTestFor(providerName = "aircraft-service", pactMethod = "unavailable",
            providerType = ProviderType.ASYNCH, pactVersion = PactSpecVersion.V3)
    void unavailableStartsCompensation(List<au.com.dius.pact.core.model.messaging.Message> messages) throws Exception {
        orchestrator.handleReply(received(messages.get(0).contentsAsBytes()));

        assertEquals(SagaState.COMPENSATING_SLOT, saga.getState());
        assertEquals("AIRCRAFT_UNAVAILABLE", saga.getFailureReason());
    }

    @Test
    @PactTestFor(providerName = "aircraft-service", pactMethod = "turnaround",
            providerType = ProviderType.ASYNCH, pactVersion = PactSpecVersion.V3)
    void turnaroundStartsCompensation(List<au.com.dius.pact.core.model.messaging.Message> messages) throws Exception {
        orchestrator.handleReply(received(messages.get(0).contentsAsBytes()));

        assertEquals(SagaState.COMPENSATING_SLOT, saga.getState());
        assertEquals("TURNAROUND", saga.getFailureReason());
    }

    private static PactDslJsonBody envelope(String type) {
        String uuid = "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}";
        return new PactDslJsonBody()
                .stringMatcher("messageId", uuid, "00000000-0000-4000-8000-000000000001")
                .stringMatcher("sagaId", uuid, "11111111-1111-4111-8111-111111111111")
                .integerType("flightId", 1)
                .stringValue("type", type)
                .numberValue("schemaVersion", 1)
                .stringType("principal", "planner")
                .numberType("occurredAt", 1798200000.5);
    }

    /** Converte a mensagem do pacto como o listener de respostas o faria. */
    private SagaMessage received(byte[] contents) throws Exception {
        var body = (ObjectNode) new ObjectMapper().readTree(contents);
        body.put("sagaId", saga.getSagaId().toString());
        body.put("flightId", saga.getFlightId());

        var properties = new MessageProperties();
        properties.setContentType(MessageProperties.CONTENT_TYPE_JSON);
        properties.setInferredArgumentType(SagaMessage.class);
        return (SagaMessage) converter.fromMessage(
                new Message(body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8), properties));
    }

    private SagaMessage reply(SagaMessageType type) {
        return SagaMessage.of(saga.getSagaId(), saga.getFlightId(), type, "participant", Map.of());
    }
}

package com.sidis.flightservice.Saga;

import com.fasterxml.jackson.databind.node.ObjectNode;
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
import com.sidis.flightservice.contract.Contracts;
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

/** O orquestrador envia um comando T3 válido e trata as respostas definidas no contrato. */
class SfoT3ConsumerContractTest {

    private final Jackson2JsonMessageConverter converter = new Jackson2JsonMessageConverter();
    private final SfoSagaRepository sagas = mock(SfoSagaRepository.class);
    private final FlightRepository flights = mock(FlightRepository.class);
    private final SagaCommandPublisher commands = mock(SagaCommandPublisher.class);
    private SfoSagaOrchestrator orchestrator;
    private SfoSagaInstance saga;
    private Flight flight;

    /** Leva a saga até ao passo T3. */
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

    @Test
    void commandMatchesContract() throws Exception {
        var body = Contracts.json(converter.toMessage(lastCommand(), new MessageProperties()).getBody());

        Contracts.assertMatches("sfo-t3/command.schema.json", body);
        assertEquals("aircraft.reserve", lastCommand().type().routingKey());
    }

    @Test
    void reservedReplyCompletesTheSaga() throws Exception {
        orchestrator.handleReply(received("reserved"));

        assertEquals(SagaState.COMPLETED, saga.getState());
    }

    @Test
    void rejectedReplyStartsCompensationWithTheReason() throws Exception {
        orchestrator.handleReply(received("rejected"));

        assertEquals(SagaState.COMPENSATING_SLOT, saga.getState());
        assertEquals("TURNAROUND", saga.getFailureReason());
        assertEquals(SagaMessageType.RELEASE_SLOT, lastCommand().type());
    }

    @Test
    void contractRejectsMissingFieldsAndWrongTypes() throws Exception {
        var missing = (ObjectNode) Contracts.read("sfo-t3/examples/rejected.json");
        missing.remove("sagaId");
        Contracts.assertViolates("sfo-t3/reply.schema.json", missing);

        var wrongType = (ObjectNode) Contracts.read("sfo-t3/examples/reserved.json");
        wrongType.put("flightId", "1");
        Contracts.assertViolates("sfo-t3/reply.schema.json", wrongType);

        var noReason = (ObjectNode) Contracts.read("sfo-t3/examples/rejected.json");
        noReason.putObject("payload");
        Contracts.assertViolates("sfo-t3/reply.schema.json", noReason);
    }

    /** Converte o exemplo do contrato como o listener de respostas o faria. */
    private SagaMessage received(String example) throws Exception {
        var body = (ObjectNode) Contracts.read("sfo-t3/examples/" + example + ".json");
        Contracts.assertMatches("sfo-t3/reply.schema.json", body);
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

    private SagaMessage lastCommand() {
        ArgumentCaptor<SagaMessage> captor = ArgumentCaptor.forClass(SagaMessage.class);
        verify(commands, atLeastOnce()).sendAfterCommit(captor.capture());
        return captor.getValue();
    }
}

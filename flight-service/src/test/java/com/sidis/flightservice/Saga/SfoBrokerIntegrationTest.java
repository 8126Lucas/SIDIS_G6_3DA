package com.sidis.flightservice.Saga;

import com.sidis.flightservice.Flight.application.AircraftSearchService;
import com.sidis.flightservice.Flight.domain.FlightStatus;
import com.sidis.flightservice.Flight.infrastructure.FlightRepository;
import com.sidis.flightservice.Flight.infrastructure.client.RouteRestClientService;
import com.sidis.flightservice.Flight.infrastructure.client.aircraft.AircraftClientDTO;
import com.sidis.flightservice.Flight.infrastructure.client.route.RouteResponse;
import com.sidis.flightservice.Saga.application.SagaStuckRetrier;
import com.sidis.flightservice.Saga.application.SfoSagaOrchestrator;
import com.sidis.flightservice.Saga.domain.SagaMessage;
import com.sidis.flightservice.Saga.domain.SagaMessageType;
import com.sidis.flightservice.Saga.domain.SagaState;
import com.sidis.flightservice.Saga.domain.SfoSagaInstance;
import com.sidis.flightservice.Saga.infrastructure.SfoSagaRepository;
import com.sidis.flightservice.Saga.infrastructure.messaging.SagaCommandPublisher;
import com.sidis.flightservice.Saga.infrastructure.messaging.SagaMessagingConfig;
import com.sidis.flightservice.Saga.infrastructure.messaging.SfoReplyListener;
import com.sidis.flightservice.infrastructure.messaging.RabbitMQConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.sidis.flightservice.Saga.domain.SagaMessageType.*;
import static com.sidis.flightservice.Saga.infrastructure.messaging.SagaMessagingConfig.*;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

/** Real flight transactions and AMQP transport. The test plays the three remote participants. */
@EnabledIfEnvironmentVariable(named = "SIDIS_TEST_RABBIT_PORT", matches = "[0-9]+")
@DataJpaTest(showSql = false, properties = {
        "spring.jpa.database-platform=org.hibernate.dialect.H2Dialect", "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.rabbitmq.addresses=127.0.0.1:${SIDIS_TEST_RABBIT_PORT}", "spring.rabbitmq.virtual-host=/",
        "spring.rabbitmq.username=guest", "spring.rabbitmq.password=guest"
})
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.ANY)
@ImportAutoConfiguration(RabbitAutoConfiguration.class)
@Import({SfoSagaOrchestrator.class, SagaCommandPublisher.class, SfoReplyListener.class,
        RabbitMQConfig.class, SagaMessagingConfig.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DirtiesContext
class SfoBrokerIntegrationTest {
    @Autowired SfoSagaOrchestrator orchestrator;
    @Autowired SfoSagaRepository sagas;
    @Autowired FlightRepository flights;
    @Autowired RabbitTemplate rabbit;
    @MockitoBean RouteRestClientService routes;
    @MockitoBean AircraftSearchService aircraft;

    @BeforeEach
    void referenceData() {
        when(routes.findByRouteId(10L)).thenReturn(new RouteResponse(10L, "OPO-LIS", "ACTIVE", "DOMESTIC",
                "OPO", "LIS", 1.0, 300.0, null, null));
        when(aircraft.spotAircraftInHangar("CS-TQA")).thenReturn(Optional.of(
                new AircraftClientDTO("CS-TQA", "A320", "AVAILABLE", null, 0.0, 0.0, List.of(), null)));
    }

    @Test
    void duplicateRouteReplyProducesOneSlotCommandAndTheFlightIsScheduled() {
        var saga = start(10);
        var validation = reply(saga, ROUTE_VALIDATED, null);
        send(validation);
        send(validation);
        command(saga, AIRPORT_COMMAND_QUEUE, RESERVE_SLOT);
        send(reply(saga, SLOT_RESERVED, null));
        command(saga, AIRCRAFT_COMMAND_QUEUE, RESERVE_AIRCRAFT);
        send(reply(saga, AIRCRAFT_RESERVED, null));
        assertOutcome(saga, SagaState.COMPLETED, FlightStatus.SCHEDULED, null);
        assertNull(rabbit.receive(AIRPORT_COMMAND_QUEUE, 250));
        assertNull(rabbit.receive(REPLY_QUEUE + ".dlq", 250));
    }

    @Test
    void curfewCompensatesT1WithoutReservingAnAircraft() {
        var saga = start(23);
        send(reply(saga, ROUTE_VALIDATED, null));
        var reservation = command(saga, AIRPORT_COMMAND_QUEUE, RESERVE_SLOT);
        assertEquals("2027-01-02T23:00", reservation.payloadString("scheduledDeparture"));
        send(reply(saga, SLOT_REJECTED, "CURFEW"));
        assertOutcome(saga, SagaState.REJECTED, FlightStatus.REJECTED, "CURFEW");
        assertNull(rabbit.receive(AIRCRAFT_COMMAND_QUEUE, 250));
        assertNull(rabbit.receive(AIRPORT_COMMAND_QUEUE, 250));
    }

    @Test
    void failedPivotWaitsForSlotReleaseBeforeRejectingTheFlight() {
        var saga = start(10);
        send(reply(saga, ROUTE_VALIDATED, null));
        command(saga, AIRPORT_COMMAND_QUEUE, RESERVE_SLOT);
        send(reply(saga, SLOT_RESERVED, null));
        command(saga, AIRCRAFT_COMMAND_QUEUE, RESERVE_AIRCRAFT);
        send(reply(saga, AIRCRAFT_REJECTED, "TURNAROUND"));
        var release = command(saga, AIRPORT_COMMAND_QUEUE, RELEASE_SLOT);
        assertEquals(saga.getSagaId().toString(), release.payloadString("sagaId"));
        assertOutcome(saga, SagaState.COMPENSATING_SLOT, FlightStatus.PENDING, "TURNAROUND");
        send(reply(saga, SLOT_RELEASED, null));
        assertOutcome(saga, SagaState.REJECTED, FlightStatus.REJECTED, "TURNAROUND");
    }

    @Test
    void lostRouteReplyTriggersResendThenCompensationWithNoSlotRequest() {
        var saga = start(10);
        // Drive two recovery ticks deterministically, independently of AMQP delivery retries.
        var recovery = new SagaStuckRetrier(sagas, orchestrator, Duration.ZERO, 2);
        recovery.retryStuckSagas();
        command(saga, ROUTE_COMMAND_QUEUE, VALIDATE_ROUTE);
        assertEquals(2, orchestrator.find(saga.getSagaId()).getAttempts());
        recovery.retryStuckSagas();
        assertOutcome(saga, SagaState.REJECTED, FlightStatus.REJECTED, "TIMEOUT_ROUTE_VALIDATION");
        assertNull(rabbit.receive(AIRPORT_COMMAND_QUEUE, 250));
    }

    private SfoSagaInstance start(int departureHour) {
        var departure = LocalDateTime.of(2027, 1, 2, departureHour, 0);
        var saga = orchestrator.start(10L, "CS-TQA", departure, departure.plusHours(1), "planner");
        var validation = command(saga, ROUTE_COMMAND_QUEUE, VALIDATE_ROUTE);
        assertEquals("10", validation.payloadString("routeId"));
        assertOutcome(saga, SagaState.AWAITING_ROUTE_VALIDATION, FlightStatus.PENDING, null);
        return saga;
    }

    private SagaMessage command(SfoSagaInstance saga, String queue, SagaMessageType expected) {
        var delivery = rabbit.receive(queue, 10_000);
        assertNotNull(delivery, "Missing " + expected);
        var properties = delivery.getMessageProperties();
        assertEquals(expected.routingKey(), properties.getReceivedRoutingKey());
        assertEquals(saga.getSagaId().toString(), properties.getCorrelationId());
        properties.setInferredArgumentType(SagaMessage.class);
        var message = (SagaMessage) rabbit.getMessageConverter().fromMessage(delivery);
        assertEquals(expected, message.type());
        assertEquals(saga.getSagaId(), message.sagaId());
        assertEquals(saga.getFlightId(), message.flightId());
        assertEquals(message.messageId().toString(), properties.getMessageId());
        return message;
    }

    private static SagaMessage reply(SfoSagaInstance saga, SagaMessageType type, String reason) {
        return SagaMessage.of(saga.getSagaId(), saga.getFlightId(), type, "planner",
                reason == null ? Map.of() : Map.of("reason", reason));
    }

    private void send(SagaMessage reply) {
        var message = rabbit.getMessageConverter().toMessage(reply, new MessageProperties());
        String participant = reply.type().routingKey().split("\\.")[1];
        message.getMessageProperties().setHeader("__TypeId__", "com.sidis." + participant + "service.Saga.SagaMessage");
        rabbit.send(REPLIES_EXCHANGE, reply.type().routingKey(), message);
    }

    private void assertOutcome(SfoSagaInstance saga, SagaState state, FlightStatus status, String reason) {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            var stored = orchestrator.find(saga.getSagaId());
            assertEquals(state, stored.getState());
            assertEquals(reason, stored.getFailureReason());
            assertEquals(status, flights.findById(saga.getFlightId()).orElseThrow().getFlightStatus());
        });
    }
}

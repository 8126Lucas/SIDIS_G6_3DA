package com.sidis.flightservice.Saga;

import com.sidis.flightservice.Flight.application.AircraftSearchService;
import com.sidis.flightservice.Flight.application.FlightChangedEvent;
import com.sidis.flightservice.Flight.domain.Flight;
import com.sidis.flightservice.Flight.domain.FlightStatus;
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
import com.sidis.flightservice.exceptions.DomainException;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;

import java.net.SocketTimeoutException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SfoSagaOrchestratorTest {

    private static final LocalDateTime DEP = LocalDateTime.of(2026, 12, 20, 10, 0);
    private static final LocalDateTime ARR = LocalDateTime.of(2026, 12, 20, 11, 0);

    @Mock SfoSagaRepository sagaRepository;
    @Mock FlightRepository flightRepository;
    @Mock SagaCommandPublisher commandPublisher;
    @Mock ApplicationEventPublisher eventPublisher;
    @Mock RouteRestClientService routeClient;
    @Mock AircraftSearchService aircraftSearchService;

    SfoSagaOrchestrator orchestrator;
    Flight flight;

    @BeforeEach
    void setUp() {
        orchestrator = new SfoSagaOrchestrator(sagaRepository, flightRepository, commandPublisher,
                eventPublisher, routeClient, aircraftSearchService);
    }

    // ---------------------------------------------------------------- start (T1)

    @Test
    void startCreatesPendingFlightAndSendsValidateRoute() {
        stubReadsAndSave();

        SfoSagaInstance saga = orchestrator.start(10L, "CS-TQA", DEP, ARR, "planner");

        assertEquals(SagaState.AWAITING_ROUTE_VALIDATION, saga.getState());
        assertEquals(FlightStatus.PENDING, flight.getFlightStatus());
        assertEquals(SagaMessageType.VALIDATE_ROUTE, lastCommand().type());
        verify(sagaRepository).save(saga);
    }

    @Test
    void startRefusesArrivalBeforeDeparture() {
        assertThrows(DomainException.class, () -> orchestrator.start(10L, "CS-TQA", ARR, DEP, "planner"));
        verifyNoInteractions(flightRepository, commandPublisher);
    }

    @Test
    void fullRouteBulkheadStopsBeforeAircraftLookupAndT1() {
        when(routeClient.findByRouteId(10L))
                .thenThrow(BulkheadFullException.createBulkheadFullException(Bulkhead.ofDefaults("routeRest")));

        assertThrows(BulkheadFullException.class, () -> orchestrator.start(10L, "CS-TQA", DEP, ARR, "planner"));
        verifyNoInteractions(aircraftSearchService, flightRepository, sagaRepository, commandPublisher, eventPublisher);
    }

    @Test
    void aircraftTimeoutStopsBeforeT1() {
        stubRoute();
        when(aircraftSearchService.spotAircraftInHangar("CS-TQA"))
                .thenThrow(new ResourceAccessException("Read timed out", new SocketTimeoutException()));

        assertThrows(ResourceAccessException.class, () -> orchestrator.start(10L, "CS-TQA", DEP, ARR, "planner"));
        verifyNoInteractions(flightRepository, sagaRepository, commandPublisher, eventPublisher);
    }

    // ---------------------------------------------------------------- success path

    @Test
    void successPathSchedulesTheFlight() {
        SfoSagaInstance saga = startedSaga();

        orchestrator.handleReply(reply(saga, SagaMessageType.ROUTE_VALIDATED));
        assertEquals(SagaMessageType.RESERVE_SLOT, lastCommand().type());

        orchestrator.handleReply(reply(saga, SagaMessageType.SLOT_RESERVED));
        assertEquals(SagaMessageType.RESERVE_AIRCRAFT, lastCommand().type());

        orchestrator.handleReply(reply(saga, SagaMessageType.AIRCRAFT_RESERVED));
        assertEquals(SagaState.COMPLETED, saga.getState());
        assertEquals(FlightStatus.SCHEDULED, flight.getFlightStatus());
    }

    // ---------------------------------------------------------------- failure paths

    @Test
    void slotRejectedByCurfewRejectsFlightWithoutOtherCompensation() {
        SfoSagaInstance saga = startedSaga();
        orchestrator.handleReply(reply(saga, SagaMessageType.ROUTE_VALIDATED));

        orchestrator.handleReply(reply(saga, SagaMessageType.SLOT_REJECTED, "CURFEW"));

        assertEquals(SagaState.REJECTED, saga.getState());
        assertEquals("CURFEW", saga.getFailureReason());
        assertEquals(FlightStatus.REJECTED, flight.getFlightStatus());
        assertNotEquals(SagaMessageType.RELEASE_SLOT, lastCommand().type());
    }

    @Test
    void aircraftRejectedReleasesSlotThenRejectsFlight() {
        SfoSagaInstance saga = startedSaga();
        orchestrator.handleReply(reply(saga, SagaMessageType.ROUTE_VALIDATED));
        orchestrator.handleReply(reply(saga, SagaMessageType.SLOT_RESERVED));

        orchestrator.handleReply(reply(saga, SagaMessageType.AIRCRAFT_REJECTED, "TURNAROUND"));
        assertEquals(SagaState.COMPENSATING_SLOT, saga.getState());
        assertEquals(SagaMessageType.RELEASE_SLOT, lastCommand().type());
        assertEquals(FlightStatus.PENDING, flight.getFlightStatus());

        orchestrator.handleReply(reply(saga, SagaMessageType.SLOT_RELEASED));
        assertEquals(SagaState.REJECTED, saga.getState());
        assertEquals("TURNAROUND", saga.getFailureReason());
        assertEquals(FlightStatus.REJECTED, flight.getFlightStatus());
    }

    @Test
    void routeRejectedRejectsFlightWithReasonFallback() {
        SfoSagaInstance saga = startedSaga();
        clearInvocations(commandPublisher);

        orchestrator.handleReply(reply(saga, SagaMessageType.ROUTE_REJECTED));

        assertEquals(SagaState.REJECTED, saga.getState());
        assertEquals("ROUTE_REJECTED", saga.getFailureReason());
        assertEquals(FlightStatus.REJECTED, flight.getFlightStatus());
        verifyNoInteractions(commandPublisher);
    }

    @Test
    void giveUpWhileCompensatingKeepsReleasingSlot() {
        SfoSagaInstance saga = startedSaga();
        orchestrator.handleReply(reply(saga, SagaMessageType.ROUTE_VALIDATED));
        orchestrator.handleReply(reply(saga, SagaMessageType.SLOT_RESERVED));
        orchestrator.handleReply(reply(saga, SagaMessageType.AIRCRAFT_REJECTED, "TURNAROUND"));
        clearInvocations(commandPublisher);

        orchestrator.giveUp(saga.getSagaId());

        assertEquals(SagaState.COMPENSATING_SLOT, saga.getState());
        assertEquals(SagaMessageType.RELEASE_SLOT, lastCommand().type());
        assertEquals(FlightStatus.PENDING, flight.getFlightStatus());
    }

    // ---------------------------------------------------------------- duplicates / recovery

    @Test
    void duplicatedReplyIsIgnored() {
        SfoSagaInstance saga = startedSaga();
        SagaMessage validated = reply(saga, SagaMessageType.ROUTE_VALIDATED);
        orchestrator.handleReply(validated);
        clearInvocations(commandPublisher);

        orchestrator.handleReply(validated);

        assertEquals(SagaState.AWAITING_SLOT, saga.getState());
        verifyNoInteractions(commandPublisher);
    }

    @Test
    void reusedMessageIdCannotAdvanceAnotherStep() {
        SfoSagaInstance saga = startedSaga();
        SagaMessage validated = reply(saga, SagaMessageType.ROUTE_VALIDATED);
        orchestrator.handleReply(validated);
        clearInvocations(commandPublisher);

        orchestrator.handleReply(new SagaMessage(validated.messageId(), saga.getSagaId(), saga.getFlightId(),
                SagaMessageType.SLOT_RESERVED, 1, "participant", validated.occurredAt(), Map.of()));

        assertEquals(SagaState.AWAITING_SLOT, saga.getState());
        verifyNoInteractions(commandPublisher);
    }

    @Test
    void duplicateAircraftConfirmationSchedulesAndPublishesOnlyOnce() {
        SfoSagaInstance saga = startedSaga();
        orchestrator.handleReply(reply(saga, SagaMessageType.ROUTE_VALIDATED));
        orchestrator.handleReply(reply(saga, SagaMessageType.SLOT_RESERVED));
        clearInvocations(eventPublisher, commandPublisher);

        SagaMessage confirmed = reply(saga, SagaMessageType.AIRCRAFT_RESERVED);
        orchestrator.handleReply(confirmed);
        orchestrator.handleReply(confirmed);
        orchestrator.handleReply(reply(saga, SagaMessageType.AIRCRAFT_RESERVED));

        assertEquals(SagaState.COMPLETED, saga.getState());
        assertEquals(FlightStatus.SCHEDULED, flight.getFlightStatus());
        verify(flightRepository).save(flight);
        verify(eventPublisher).publishEvent(any(FlightChangedEvent.class));
        verifyNoInteractions(commandPublisher);
    }

    @Test
    void duplicateCompensationRepliesRejectFlightOnlyOnce() {
        SfoSagaInstance saga = startedSaga();
        orchestrator.handleReply(reply(saga, SagaMessageType.ROUTE_VALIDATED));
        orchestrator.handleReply(reply(saga, SagaMessageType.SLOT_RESERVED));
        SagaMessage rejection = reply(saga, SagaMessageType.AIRCRAFT_REJECTED, "TURNAROUND");
        orchestrator.handleReply(rejection);
        clearInvocations(eventPublisher, commandPublisher);
        orchestrator.handleReply(rejection);
        SagaMessage released = reply(saga, SagaMessageType.SLOT_RELEASED);
        orchestrator.handleReply(released);
        orchestrator.handleReply(released);
        orchestrator.handleReply(reply(saga, SagaMessageType.SLOT_RELEASED));

        verifyNoInteractions(commandPublisher);
        verify(flightRepository).save(flight);
        verify(eventPublisher).publishEvent(any(FlightChangedEvent.class));
        assertEquals(SagaState.REJECTED, saga.getState());
        assertEquals("TURNAROUND", saga.getFailureReason());
    }

    @Test
    void resendSendsTheCommandOfTheCurrentStep() {
        SfoSagaInstance saga = startedSaga();
        orchestrator.handleReply(reply(saga, SagaMessageType.ROUTE_VALIDATED));
        clearInvocations(commandPublisher);

        orchestrator.resendCurrentCommand(saga.getSagaId());

        assertEquals(SagaMessageType.RESERVE_SLOT, lastCommand().type());
    }

    @Test
    void giveUpWhileWaitingForSlotReleasesItAndRejects() {
        SfoSagaInstance saga = startedSaga();
        orchestrator.handleReply(reply(saga, SagaMessageType.ROUTE_VALIDATED));

        orchestrator.giveUp(saga.getSagaId());

        assertEquals(SagaState.REJECTED, saga.getState());
        assertEquals(SagaMessageType.RELEASE_SLOT, lastCommand().type());
    }

    @Test
    void giveUpWhileWaitingForPivotKeepsRetrying() {
        SfoSagaInstance saga = startedSaga();
        orchestrator.handleReply(reply(saga, SagaMessageType.ROUTE_VALIDATED));
        orchestrator.handleReply(reply(saga, SagaMessageType.SLOT_RESERVED));

        orchestrator.giveUp(saga.getSagaId());

        assertEquals(SagaState.AWAITING_AIRCRAFT, saga.getState());
        assertEquals(SagaMessageType.RESERVE_AIRCRAFT, lastCommand().type());
    }

    // ---------------------------------------------------------------- helpers

    private void stubRoute() {
        RouteResponse route = new RouteResponse(10L, "OPO-LIS", "ACTIVE", "DOMESTIC", "OPO", "LIS",
                1.0, 300.0, null, null);
        when(routeClient.findByRouteId(10L)).thenReturn(route);
    }

    private void stubReadsAndSave() {
        stubRoute();
        AircraftClientDTO aircraft = new AircraftClientDTO("CS-TQA", "A320", "AVAILABLE",
                null, 0.0, 0.0, List.of(), null);
        when(aircraftSearchService.spotAircraftInHangar("CS-TQA")).thenReturn(Optional.of(aircraft));
        when(flightRepository.saveAndFlush(any(Flight.class))).thenAnswer(inv -> {
            flight = inv.getArgument(0);
            ReflectionTestUtils.setField(flight, "flightId", 1L);
            return flight;
        });
    }

    private SfoSagaInstance startedSaga() {
        stubReadsAndSave();
        SfoSagaInstance saga = orchestrator.start(10L, "CS-TQA", DEP, ARR, "planner");
        lenient().when(sagaRepository.findById(saga.getSagaId())).thenReturn(Optional.of(saga));
        lenient().when(flightRepository.findById(1L)).thenAnswer(inv -> Optional.of(flight));
        return saga;
    }

    private SagaMessage lastCommand() {
        ArgumentCaptor<SagaMessage> captor = ArgumentCaptor.forClass(SagaMessage.class);
        verify(commandPublisher, atLeastOnce()).sendAfterCommit(captor.capture());
        return captor.getValue();
    }

    private static SagaMessage reply(SfoSagaInstance saga, SagaMessageType type) {
        return SagaMessage.of(saga.getSagaId(), saga.getFlightId(), type, "participant", Map.of());
    }

    private static SagaMessage reply(SfoSagaInstance saga, SagaMessageType type, String reason) {
        return SagaMessage.of(saga.getSagaId(), saga.getFlightId(), type, "participant", Map.of("reason", reason));
    }
}

package com.sidis.flightservice.Saga.application;

import com.sidis.flightservice.Flight.application.AircraftSearchService;
import com.sidis.flightservice.Flight.application.FlightChangedEvent;
import com.sidis.flightservice.Flight.application.FlightReadModelMapper;
import com.sidis.flightservice.Flight.domain.AircraftReference;
import com.sidis.flightservice.Flight.domain.Flight;
import com.sidis.flightservice.Flight.domain.RouteReference;
import com.sidis.flightservice.Flight.infrastructure.FlightRepository;
import com.sidis.flightservice.Flight.infrastructure.client.RouteRestClientService;
import com.sidis.flightservice.Flight.infrastructure.client.aircraft.AircraftClientDTO;
import com.sidis.flightservice.Flight.infrastructure.client.route.RouteResponse;
import com.sidis.flightservice.Saga.domain.SagaMessage;
import com.sidis.flightservice.Saga.domain.SagaMessageType;
import com.sidis.flightservice.Saga.domain.SfoSagaInstance;
import com.sidis.flightservice.Saga.infrastructure.SfoSagaRepository;
import com.sidis.flightservice.Saga.infrastructure.messaging.SagaCommandPublisher;
import com.sidis.flightservice.exceptions.DomainException;
import com.sidis.flightservice.exceptions.ResourceNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * Orchestrator of the "Schedule Flight Operation" (SFO) Saga.
 *
 * <pre>
 * T1  flight-service    create flight PENDING                         compensable (flight → REJECTED)
 * T2a route-service     route is active                               read-only, nothing to compensate
 * T2b airport-service   certification + R0 curfew + reserve slot      compensable (RELEASE_SLOT)
 * T3  aircraft-service  reserve aircraft (36 min turnaround, no maintenance)   PIVOT
 * T4  flight-service    flight → SCHEDULED                            retriable (local)
 * </pre>
 *
 * Every public method is one local transaction: it changes the Saga (and possibly the flight) and
 * registers the next command, which is only sent after the commit.
 *
 * <p>Compensations (#53) run in reverse order of the completed steps: a failure before the pivot only
 * compensates T1 (flight REJECTED); a failure in T3 first releases the slot (T2b) and only after
 * SLOT_RELEASED rejects the flight. The flight is never deleted, so the outcome stays auditable.</p>
 */
@Service
public class SfoSagaOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(SfoSagaOrchestrator.class);

    private final SfoSagaRepository sagaRepository;
    private final FlightRepository flightRepository;
    private final SagaCommandPublisher commandPublisher;
    private final ApplicationEventPublisher eventPublisher;
    private final RouteRestClientService routeClient;
    private final AircraftSearchService aircraftSearchService;

    public SfoSagaOrchestrator(SfoSagaRepository sagaRepository,
                               FlightRepository flightRepository,
                               SagaCommandPublisher commandPublisher,
                               ApplicationEventPublisher eventPublisher,
                               RouteRestClientService routeClient,
                               AircraftSearchService aircraftSearchService) {
        this.sagaRepository = sagaRepository;
        this.flightRepository = flightRepository;
        this.commandPublisher = commandPublisher;
        this.eventPublisher = eventPublisher;
        this.routeClient = routeClient;
        this.aircraftSearchService = aircraftSearchService;
    }

    // =====================================================================================
    // Start: T1
    // =====================================================================================

    /**
     * Starts a new SFO Saga. Before T1 the orchestrator reads (query side) the route and the aircraft,
     * only to fill the references of the flight; the authoritative checks are done by the participants
     * in T2a, T2b and T3. If these reads fail the Saga is refused, which is also the behaviour required
     * when Airports &amp; Routes is unavailable (WP3, graceful degradation).
     */
    @Transactional
    public SfoSagaInstance start(Long routeId, String aircraftRegistration,
                                 LocalDateTime scheduledDeparture, LocalDateTime scheduledArrival,
                                 String principal) {
        if (!scheduledArrival.isAfter(scheduledDeparture)) {
            throw new DomainException("Scheduled arrival must be after scheduled departure");
        }

        RouteResponse route = routeClient.findByRouteId(routeId);
        if (route == null) {
            throw new ResourceNotFoundException("Route " + routeId + " not found");
        }
        AircraftClientDTO aircraft = aircraftSearchService.spotAircraftInHangar(aircraftRegistration)
                .orElseThrow(() -> new ResourceNotFoundException("Aircraft " + aircraftRegistration + " not found"));

        // T1: flight created in PENDING (semantic lock: other Sagas see it as "in progress")
        Flight flight = Flight.pending(
                new RouteReference(route.routeId(), route.originAirportIata(), route.routeName(),
                        route.destinationAirportIata()),
                new AircraftReference(aircraft.registrationNumber()),
                scheduledDeparture, scheduledArrival);
        flight = flightRepository.saveAndFlush(flight);
        publishReadModel(flight);

        SfoSagaInstance saga = SfoSagaInstance.start(
                flight.getFlightId(), route.routeId(), route.originAirportIata(), route.destinationAirportIata(),
                aircraft.registrationNumber(), aircraft.modelName(),
                scheduledDeparture, scheduledArrival, principal);
        sendCurrentCommand(saga);
        sagaRepository.save(saga);
        eventPublisher.publishEvent(SfoSagaEvent.from(saga));

        log.info("SFO saga started sagaId={} flightId={} aircraft={}",
                saga.getSagaId(), flight.getFlightId(), aircraft.registrationNumber());
        return saga;
    }

    // =====================================================================================
    // Replies
    // =====================================================================================

    @Transactional
    public void handleReply(SagaMessage reply) {
        SfoSagaInstance saga = sagaRepository.findById(reply.sagaId()).orElse(null);
        if (saga == null) {
            log.warn("SFO reply for unknown saga sagaId={} type={}", reply.sagaId(), reply.type());
            return;
        }
        if (!saga.acceptReply(reply)) {
            log.info("SFO reply ignored (duplicate, invalid or stale) sagaId={} state={} type={}",
                    saga.getSagaId(), saga.getState(), reply.type());
            return;
        }

        String reason = reply.payloadString("reason");
        if (reason == null) {
            reason = reply.type().name();
        }
        switch (reply.type()) {
            case ROUTE_VALIDATED -> {
                saga.routeValidated();
                sendCurrentCommand(saga);                       // → RESERVE_SLOT (T2b)
            }
            case SLOT_RESERVED -> {
                saga.slotReserved();
                sendCurrentCommand(saga);                       // → RESERVE_AIRCRAFT (T3)
            }
            case AIRCRAFT_RESERVED -> {
                Flight flight = loadFlight(saga);               // T4
                flight.confirmScheduled();
                flightRepository.save(flight);
                publishReadModel(flight);
                saga.complete();
                eventPublisher.publishEvent(SfoSagaEvent.from(saga));
            }
            case ROUTE_REJECTED, SLOT_REJECTED ->              // nothing reserved yet: compensate T1 only
                    rejectFlight(saga, reason);
            case AIRCRAFT_REJECTED -> {                         // pivot failed: undo T2b, then T1
                saga.startSlotCompensation(reason);
                sendCurrentCommand(saga);                       // → RELEASE_SLOT
            }
            case SLOT_RELEASED ->
                    rejectFlight(saga, saga.getFailureReason());
            default -> throw new IllegalArgumentException("Not a reply: " + reply.type());
        }
        sagaRepository.save(saga);
        log.info("SFO saga sagaId={} handled {} -> {}", saga.getSagaId(), reply.type(), saga.getState());
    }

    // =====================================================================================
    // Recovery (used by SagaStuckRetrier)
    // =====================================================================================

    /** Sends again the command of the current step. Participants are idempotent by sagaId. */
    @Transactional
    public void resendCurrentCommand(UUID sagaId) {
        sagaRepository.findById(sagaId)
                .filter(saga -> !saga.getState().isTerminal())
                .ifPresent(saga -> {
                    log.warn("SFO saga sagaId={} resending command of state {} (attempt {})",
                            sagaId, saga.getState(), saga.getAttempts() + 1);
                    sendCurrentCommand(saga);
                    sagaRepository.save(saga);
                });
    }

    /**
     * A participant never answered after the maximum number of attempts.
     * <ul>
     *   <li>before the slot was confirmed: release it anyway (no-op if it was never reserved) and reject;</li>
     *   <li>waiting for T3 (pivot) or for a compensation: keep retrying, never give up, because giving up
     *       could leave an aircraft or a slot reserved for a flight that does not exist.</li>
     * </ul>
     */
    @Transactional
    public void giveUp(UUID sagaId) {
        sagaRepository.findById(sagaId).ifPresent(saga -> {
            switch (saga.getState()) {
                case AWAITING_ROUTE_VALIDATION -> rejectFlight(saga, "TIMEOUT_ROUTE_VALIDATION");
                case AWAITING_SLOT -> {
                    // the slot may have been reserved and the reply lost: release it by sagaId
                    commandPublisher.sendAfterCommit(SagaMessage.of(saga.getSagaId(), saga.getFlightId(),
                            SagaMessageType.RELEASE_SLOT, saga.getPrincipal(), Map.of("sagaId", saga.getSagaId())));
                    rejectFlight(saga, "TIMEOUT_SLOT_RESERVATION");
                }
                default -> {
                    resendCurrentCommand(sagaId);
                    return;
                }
            }
            sagaRepository.save(saga);
        });
    }

    @Transactional(readOnly = true)
    public SfoSagaInstance find(UUID sagaId) {
        return sagaRepository.findById(sagaId)
                .orElseThrow(() -> new ResourceNotFoundException("Saga " + sagaId + " not found"));
    }

    // =====================================================================================
    // helpers
    // =====================================================================================

    /** Compensation of T1: the flight is never deleted, it becomes REJECTED. */
    private void rejectFlight(SfoSagaInstance saga, String reason) {
        Flight flight = loadFlight(saga);
        flight.reject();
        flightRepository.save(flight);
        publishReadModel(flight);
        saga.reject(reason);
        eventPublisher.publishEvent(SfoSagaEvent.from(saga));
        log.info("SFO saga rejected sagaId={} flightId={} reason={}",
                saga.getSagaId(), saga.getFlightId(), reason);
    }

    private void sendCurrentCommand(SfoSagaInstance saga) {
        SagaMessage command = switch (saga.getState()) {
            case AWAITING_ROUTE_VALIDATION -> command(saga, SagaMessageType.VALIDATE_ROUTE,
                    Map.of("routeId", saga.getRouteId()));
            case AWAITING_SLOT -> command(saga, SagaMessageType.RESERVE_SLOT, Map.of(
                    "routeId", saga.getRouteId(),
                    "originIata", saga.getOriginIata(),
                    "destinationIata", saga.getDestinationIata(),
                    "aircraftModelName", saga.getAircraftModelName(),
                    "scheduledDeparture", saga.getWindowStart().toString()));
            case AWAITING_AIRCRAFT -> command(saga, SagaMessageType.RESERVE_AIRCRAFT, Map.of(
                    "registrationNumber", saga.getAircraftRegistration(),
                    "windowStart", saga.getWindowStart().toString(),
                    "windowEnd", saga.getWindowEnd().toString()));
            case COMPENSATING_SLOT -> command(saga, SagaMessageType.RELEASE_SLOT,
                    Map.of("sagaId", saga.getSagaId()));
            case COMPLETED, REJECTED -> null;
        };
        if (command != null) {
            saga.commandSent();
            commandPublisher.sendAfterCommit(command);
        }
    }

    private SagaMessage command(SfoSagaInstance saga, SagaMessageType type, Map<String, Object> payload) {
        return SagaMessage.of(saga.getSagaId(), saga.getFlightId(), type, saga.getPrincipal(), payload);
    }

    private Flight loadFlight(SfoSagaInstance saga) {
        return flightRepository.findById(saga.getFlightId())
                .orElseThrow(() -> new IllegalStateException(
                        "Flight " + saga.getFlightId() + " of saga " + saga.getSagaId() + " not found"));
    }

    private void publishReadModel(Flight flight) {
        eventPublisher.publishEvent(new FlightChangedEvent(FlightReadModelMapper.from(flight)));
    }
}

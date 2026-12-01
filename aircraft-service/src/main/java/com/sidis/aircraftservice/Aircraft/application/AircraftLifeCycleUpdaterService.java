package com.sidis.aircraftservice.Aircraft.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sidis.aircraftservice.Aircraft.domain.Aircraft;
import com.sidis.aircraftservice.Aircraft.domain.AircraftAvailability;
import com.sidis.aircraftservice.Aircraft.domain.AircraftEvent;
import com.sidis.aircraftservice.Aircraft.infrastructure.AircraftEventJpaRepository;
import com.sidis.aircraftservice.Aircraft.infrastructure.EventStoreImpl;
import com.sidis.aircraftservice.exceptions.DomainException;
import com.sidis.aircraftservice.exceptions.ResourceNotFoundException;
import com.sidis.aircraftservice.infrastructure.messaging.AircraftSyncEvent;
import com.sidis.aircraftservice.infrastructure.messaging.RabbitMQConfig;
import jakarta.transaction.Transactional;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class AircraftLifeCycleUpdaterService {
    private final EventStoreImpl eventStore;
    private final AircraftEventJpaRepository eventRepository;
    private final ObjectMapper objectMapper;
    private final RabbitTemplate rabbitTemplate;

    public AircraftLifeCycleUpdaterService(EventStoreImpl eventStore,
                                           AircraftEventJpaRepository eventRepository,
                                           ObjectMapper objectMapper,
                                           RabbitTemplate rabbitTemplate) {
        this.eventStore = eventStore;
        this.eventRepository = eventRepository;
        this.objectMapper = objectMapper;
        this.rabbitTemplate = rabbitTemplate;
    }

    @Transactional
    public void changeAvailability(String registrationNumber, AircraftAvailability newStatus) {
        List<AircraftEvent> eventStream = eventRepository.findByAggregateIdOrderByVersionAsc(registrationNumber);
        if (eventStream.isEmpty()) {
            throw new ResourceNotFoundException("Aircraft not found in Event Store");
        }
        Aircraft aircraft = Aircraft.rehydrate(eventStream);

        String eventName;
        if (newStatus == AircraftAvailability.AVAILABLE) {
            aircraft.activateAircraft();
            eventName = "AircraftActivated";
        } else if (newStatus == AircraftAvailability.INACTIVE) {
            aircraft.retireAircraft();
            eventName = "AircraftRetired";
        } else if (newStatus == AircraftAvailability.MAINTENANCE) {
            aircraft.sendToMaintenance();
            eventName = "AircraftSentToMaintenance";
        } else if (newStatus == AircraftAvailability.IN_FLIGHT) {
            aircraft.sendAircraftInFlight();
            eventName = "AircraftSentInFlight";
        } else {
            throw new DomainException("Status is not supported.");
        }

        Map<String, Object> eventPayload = new HashMap<>();
        eventPayload.put("status", aircraft.getStatus().name());


        try {
            String payloadJson = objectMapper.writeValueAsString(eventPayload);
            eventStore.append(aircraft.getRegistrationNumber(), aircraft.getVersion() + 1, eventName, payloadJson);
        } catch (JsonProcessingException e) {
            throw new DomainException("Internal error serializing Aircraft status change.");
        }

        AircraftSyncEvent event = new AircraftSyncEvent(
                aircraft.getRegistrationNumber(),
                aircraft.getModel().getModelName(),
                aircraft.getStatus().name(),
                aircraft.getManufacturingDate(),
                aircraft.getTotalOperationalHours(),
                aircraft.getTotalFlightHours(),
                aircraft.getMeanRange(),
                aircraft.getFeatures()
        );
        rabbitTemplate.convertAndSend(
                RabbitMQConfig.AIRCRAFT_EXCHANGE_NAME,
                "aircraft.event.updated",
                event
        );
    }
}
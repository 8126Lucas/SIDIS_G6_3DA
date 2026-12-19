package com.sidis.aircraftservice.Aircraft.application;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sidis.aircraftservice.Aircraft.domain.Aircraft;
import com.sidis.aircraftservice.Aircraft.infrastructure.EventStoreImpl;
import com.sidis.aircraftservice.AircraftCatalog.domain.AircraftModel;
import com.sidis.aircraftservice.AircraftCatalog.domain.AircraftSpecs;
import com.sidis.aircraftservice.AircraftCatalog.infrastructure.AircraftModelCommandRepository;
import com.sidis.aircraftservice.UseCase;
import com.sidis.aircraftservice.exceptions.DomainException;
import com.sidis.aircraftservice.infrastructure.messaging.AfterCommitRabbitMqPublisher;
import com.sidis.aircraftservice.infrastructure.messaging.AircraftSyncEvent;
import com.sidis.aircraftservice.infrastructure.messaging.RabbitMQConfig;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Use case: a FLIGHT_PLANNER adds a new aircraft instance to the company aircraft.
 *
 * <p>Given an  manufacturer, model name, seating capacity, fuel capacity, maximum range, and cruising speed,
 * this use case saves a new {@link AircraftModel} to the catalog.</p>
 *
 * <p>If the model name is already in the catalog the database unique constraint on the
 * {@code modelName} column will reject the duplicate.</p>
 */

@UseCase
public class AddAircraftUseCase {
    private final EventStoreImpl eventStore;
    private final ObjectMapper objectMapper;
    private final AircraftModelCommandRepository aircraftModelCommandRepository;
    private final ApplicationEventPublisher eventPublisher;

    public AddAircraftUseCase(EventStoreImpl eventStore,
                              ObjectMapper objectMapper,
                              AircraftModelCommandRepository aircraftModelCommandRepository,
                              ApplicationEventPublisher eventPublisher) {
        this.eventStore = eventStore;
        this.objectMapper = objectMapper;
        this.aircraftModelCommandRepository = aircraftModelCommandRepository;
        this.eventPublisher = eventPublisher;
    }

    /**
     * Looks up the model for the given modelName, creates a {@link AircraftModel}
     *with the given {@link AircraftSpecs},manufacturer,name and persists it.
     * @param registrationNumber the registration number of the aircraft;
     * @param modelName the name of the model of the aircraft;
     * @param manufacturingDate the manufacturing date of the aircraft;
     * @param totalOperationalHours the number of hours that the aircraft has operated since getting out of factory;
     * @param totalFlightHours the number of hours that the aircraft has fled since getting out of factory;
     */
    @Transactional
    public void execute(String registrationNumber, String modelName, LocalDate manufacturingDate,
                        Double totalOperationalHours, Double totalFlightHours) {
        Optional<AircraftModel> model = aircraftModelCommandRepository.findByModelName(modelName);
        if(model.isPresent()) {
            Map<String, Object> eventPayload = new HashMap<>();
            eventPayload.put("model", model.get());
            eventPayload.put("manufacturingDate", manufacturingDate.toString());
            eventPayload.put("totalOperationalHours", totalOperationalHours);
            eventPayload.put("totalFlightHours", totalFlightHours);
            eventPayload.put("meanRange", 0.0);
            eventPayload.put("status", "INACTIVE");

            try {
                String payloadJson = objectMapper.writeValueAsString(eventPayload);
                eventStore.append(registrationNumber, 1, "AircraftRegistered", payloadJson);

            } catch (JsonProcessingException e) {
                throw new DomainException("Internal error serializing Aircraft data.");
            }

            Aircraft aircraft = new Aircraft(registrationNumber, model.get(), manufacturingDate, totalOperationalHours,totalFlightHours);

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
            eventPublisher.publishEvent(new AfterCommitRabbitMqPublisher.PendingMessage(
                    RabbitMQConfig.AIRCRAFT_EXCHANGE_NAME,
                    "aircraft.event.created",
                    event
            ));
        }
        else {
            throw new DomainException("Aircraft Model does not exist!");
        }
    }

    /**
     * Adds a model to persist
     * @param aircraft the model object to be persisted
     */
    @Transactional
    public void execute(Aircraft aircraft) {
        Map<String, Object> eventPayload = new HashMap<>();
        eventPayload.put("model", aircraft.getModel());
        eventPayload.put("manufacturingDate", aircraft.getManufacturingDate().toString());
        eventPayload.put("totalOperationalHours", aircraft.getTotalOperationalHours());
        eventPayload.put("totalFlightHours", aircraft.getTotalFlightHours());
        eventPayload.put("meanRange", aircraft.getMeanRange());
        eventPayload.put("status", aircraft.getStatus().name());

        try {
            String payloadJson = objectMapper.writeValueAsString(eventPayload);
            eventStore.append(aircraft.getRegistrationNumber(), 1, "AircraftRegistered", payloadJson);

        } catch (JsonProcessingException e) {
            throw new DomainException("Internal error serializing Aircraft data.");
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
        eventPublisher.publishEvent(new AfterCommitRabbitMqPublisher.PendingMessage(
                RabbitMQConfig.AIRCRAFT_EXCHANGE_NAME,
                "aircraft.event.created",
                event
        ));
    }
}

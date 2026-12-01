package com.sidis.aircraftservice.infrastructure.messaging;

import com.sidis.aircraftservice.Aircraft.domain.Aircraft;
import com.sidis.aircraftservice.Aircraft.domain.AircraftAvailability;
import com.sidis.aircraftservice.Aircraft.domain.AircraftEvent;
import com.sidis.aircraftservice.Aircraft.domain.AircraftRedis;
import com.sidis.aircraftservice.Aircraft.infrastructure.AircraftEventJpaRepository;
import com.sidis.aircraftservice.Aircraft.infrastructure.AircraftQueryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Component
public class AircraftRedisProjector {
    private static final Logger log = LoggerFactory.getLogger(AircraftRedisProjector.class);
    private final AircraftQueryRepository aircraftQueryRepository;
    private final AircraftEventJpaRepository eventRepository;

    public AircraftRedisProjector(AircraftQueryRepository aircraftQueryRepository,
                                  AircraftEventJpaRepository eventRepository) {
        this.aircraftQueryRepository = aircraftQueryRepository;
        this.eventRepository = eventRepository;
    }

    @RabbitListener(queues = RabbitMQConfig.AIRCRAFT_SYNC_QUEUE)
    public void syncAircraftToRedis(AircraftSyncEvent event) {
        log.info("Sync event received for aircraft: {}", event.registrationNumber());

        AircraftRedis aircraftRedis = aircraftQueryRepository.findById(event.registrationNumber())
                .orElseGet(AircraftRedis::new);

        aircraftRedis.setRegistrationNumber(event.registrationNumber());
        aircraftRedis.setModelName(event.modelName());
        aircraftRedis.setStatus(AircraftAvailability.valueOf(event.status()));
        aircraftRedis.setManufacturingDate(event.manufacturingDate());
        aircraftRedis.setTotalOperationalHours(event.totalOperationalHours());
        aircraftRedis.setTotalFlightHours(event.totalFlightHours());
        aircraftRedis.setMeanRange(event.meanRange());
        aircraftRedis.setFeatures(event.features());

        aircraftQueryRepository.save(aircraftRedis);

        log.info("Redis cache updated successfully for aircraft: {}", event.registrationNumber());
    }

    public void rebuildFromEventStore() {
        log.info("Starting full Redis Read Model rebuild from Event Store...");
        aircraftQueryRepository.deleteAll();

        Map<String, List<AircraftEvent>> streamsByAircraft = eventRepository
                .findAllByOrderByAggregateIdAscVersionAsc()
                .stream()
                .collect(Collectors.groupingBy(AircraftEvent::getAggregateId));

        streamsByAircraft.forEach((registration, eventStream) -> {
            Aircraft rehydrated = Aircraft.rehydrate(eventStream);

            AircraftRedis redis = new AircraftRedis();
            redis.setRegistrationNumber(rehydrated.getRegistrationNumber());
            redis.setModelName(rehydrated.getModel().getModelName());
            redis.setStatus(rehydrated.getStatus());
            redis.setManufacturingDate(rehydrated.getManufacturingDate());
            redis.setTotalOperationalHours(rehydrated.getTotalOperationalHours());
            redis.setTotalFlightHours(rehydrated.getTotalFlightHours());
            redis.setMeanRange(rehydrated.getMeanRange());
            redis.setFeatures(rehydrated.getFeatures());

            aircraftQueryRepository.save(redis);
        });

        log.info("Completed Redis rebuild for {} aircrafts", streamsByAircraft.size());
    }
}
package com.sidis.aircraftservice;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sidis.aircraftservice.Aircraft.domain.*;
import com.sidis.aircraftservice.Aircraft.infrastructure.AircraftEventJpaRepository;
import com.sidis.aircraftservice.Aircraft.infrastructure.EventStoreImpl;
import com.sidis.aircraftservice.AircraftCatalog.domain.AircraftModel;
import com.sidis.aircraftservice.AircraftCatalog.domain.AircraftSpecs;
import com.sidis.aircraftservice.AircraftCatalog.domain.AircraftSpecsRedis;
import com.sidis.aircraftservice.AircraftCatalog.infrastructure.AircraftModelCommandRepository;
import com.sidis.aircraftservice.infrastructure.messaging.AircraftModelSyncEvent;
import com.sidis.aircraftservice.infrastructure.messaging.AircraftSyncEvent;
import com.sidis.aircraftservice.infrastructure.messaging.RabbitMQConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.util.*;

@Component
public class Bootstrap implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(Bootstrap.class);
    private final AircraftModelCommandRepository aircraftModelRepository;
    private final EventStoreImpl eventStore;
    private final AircraftEventJpaRepository eventRepository;
    private final ObjectMapper objectMapper;
    private final RabbitTemplate rabbitTemplate;

    public Bootstrap(AircraftModelCommandRepository aircraftModelRepository,
                     EventStoreImpl eventStore,
                     AircraftEventJpaRepository eventRepository,
                     ObjectMapper objectMapper,
                     RabbitTemplate rabbitTemplate) {
        this.aircraftModelRepository = aircraftModelRepository;
        this.eventStore = eventStore;
        this.eventRepository = eventRepository;
        this.objectMapper = objectMapper;
        this.rabbitTemplate = rabbitTemplate;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (aircraftModelRepository.count() == 0) seedAircraftModels();
        if (eventRepository.count() == 0) seedAircraft();
        republishModels();
    }
    
    private void republishModels() {
        List<AircraftModel> models = aircraftModelRepository.findAll();
        for (AircraftModel model : models) {
            AircraftSpecsRedis specs = new AircraftSpecsRedis(
                    model.getAircraftModelSpecs().getFuelCapacity(),
                    model.getAircraftModelSpecs().getMaximumRange(),
                    model.getAircraftModelSpecs().getCruisingSpeed(),
                    model.getAircraftModelSpecs().getStandardSeatingCapacity());
            rabbitTemplate.convertAndSend(RabbitMQConfig.MODEL_EXCHANGE_NAME,
                    "aircraftmodel.event.created",
                    new AircraftModelSyncEvent(model.getModelName(), model.getModelImage(),
                            model.getManufacturer(), specs));
        }
        log.info("Republished {} models", models.size());
    }


    private void seedAircraftModels() {
        List<AircraftModel> initialAircraftModels = List.of(
                new AircraftModel(
                        "737-800",
                        "Boeing",
                        new AircraftSpecs(70500.0, 5436.0, 842.0, 189),
                        List.of("b737-800-front.jpg", "b737-800-side.jpg", "b737-800-cabin.jpg")
                ),

                new AircraftModel(
                        "737 MAX 8",
                        "Boeing",
                        new AircraftSpecs(82000.0, 6570.0, 839.0, 178),
                        List.of("b737-max8-1.jpg", "b737-max8-2.jpg")
                ),

                new AircraftModel(
                        "A320neo",
                        "Airbus",
                        new AircraftSpecs(79000.0, 6300.0, 828.0, 180),
                        List.of("a320neo-1.jpg", "a320neo-2.jpg", "a320neo-cockpit.jpg")
                ),

                new AircraftModel(
                        "A321neo",
                        "Airbus",
                        new AircraftSpecs(97000.0, 7400.0, 828.0, 220),
                        List.of("a321neo-1.jpg", "a321neo-2.jpg")
                ),

                new AircraftModel(
                        "A350-900",
                        "Airbus",
                        new AircraftSpecs(280000.0, 15000.0, 903.0, 300),
                        List.of("a350-900-1.jpg", "a350-900-2.jpg", "a350-interior.jpg")
                ),

                new AircraftModel(
                        "A380-800",
                        "Airbus",
                        new AircraftSpecs(575000.0, 15200.0, 903.0, 500),
                        List.of("a380-1.jpg", "a380-2.jpg", "a380-double-deck.jpg")
                ),

                new AircraftModel(
                        "787-9 Dreamliner",
                        "Boeing",
                        new AircraftSpecs(254000.0, 14140.0, 913.0, 296),
                        List.of("b787-9-1.jpg", "b787-9-cabin.jpg")
                ),

                new AircraftModel(
                        "787-10 Dreamliner",
                        "Boeing",
                        new AircraftSpecs(254000.0, 11800.0, 903.0, 330),
                        List.of("b787-10-1.jpg", "b787-10-2.jpg")
                ),

                new AircraftModel(
                        "777-300ER",
                        "Boeing",
                        new AircraftSpecs(351500.0, 13600.0, 905.0, 396),
                        List.of("b777-300er-1.jpg", "b777-300er-cabin.jpg")
                ),

                new AircraftModel(
                        "E195-E2",
                        "Embraer",
                        new AircraftSpecs(61500.0, 4815.0, 870.0, 132),
                        List.of("e195-e2-1.jpg", "e195-e2-2.jpg")
                ),

                new AircraftModel(
                        "E190-E2",
                        "Embraer",
                        new AircraftSpecs(56700.0, 4537.0, 870.0, 114),
                        List.of("e190-e2-1.jpg", "e190-e2-cabin.jpg")
                ),

                new AircraftModel(
                        "CRJ900",
                        "Bombardier",
                        new AircraftSpecs(34000.0, 2871.0, 880.0, 90),
                        List.of("crj900-1.jpg", "crj900-2.jpg")
                ),

                new AircraftModel(
                        "ATR 72-600",
                        "ATR",
                        new AircraftSpecs(23000.0, 1528.0, 510.0, 78),
                        List.of("atr72-1.jpg", "atr72-cabin.jpg")
                )
        );

        aircraftModelRepository.saveAll(initialAircraftModels);
    }

    private void seedAircraft() {
        AircraftModel b737 = aircraftModelRepository
                .findByModelName("737-800")
                .orElseThrow();

        new AircraftHistorySimulator("CS-TUA", b737, LocalDate.of(2018, 5, 10), 12500.0, 9800.0)
                .configureSeating(new SeatingPack(189, "3-3"))
                .addFeature("Wi-Fi")
                .addFeature("USB Charging")
                .addCertification(new AircraftCertification(
                        "EASA Safety Compliance Approval", "SAFETY",
                        LocalDate.of(2023, 6, 1), LocalDate.of(2026, 6, 1)))
                .installComponent(new InstalledComponent(
                        "CFM56-7B-001", "CFM56-7B", "ACTIVE"))
                .retireAircraft()
                .publishSyncEvent();

        new AircraftHistorySimulator("D-ABXA", b737, LocalDate.of(2016, 2, 18), 18500.0, 14200.0)
                .configureSeating(new SeatingPack(189, "3-3"))
                .addFeature("Wi-Fi")
                .addCertification(new AircraftCertification(
                        "ICAO Operational Certification", "OPERATIONAL",
                        LocalDate.of(2021, 1, 10), LocalDate.of(2024, 1, 10)))
                .installComponent(new InstalledComponent(
                        "CFM56-7B-002", "CFM56-7B", "ACTIVE"))
                .activateAircraft()
                .publishSyncEvent();


        AircraftModel a320 = aircraftModelRepository
                .findByModelName("A320neo")
                .orElseThrow();

        new AircraftHistorySimulator("TEST-002", a320, LocalDate.of(2022, 1, 1), 1000.0, 800.0)
                .configureSeating(new SeatingPack(180, "3-3"))
                .publishSyncEvent();

        new AircraftHistorySimulator("F-HXKA", a320, LocalDate.of(2020, 9, 5), 8200.0, 6100.0)
                .configureSeating(new SeatingPack(180, "3-3"))
                .addFeature("Wi-Fi")
                .addFeature("In-flight Entertainment")
                .addCertification(new AircraftCertification(
                        "EASA Airworthiness Certificate",
                        "SAFETY",
                        LocalDate.of(2022, 4, 12),
                        LocalDate.of(2025, 4, 12)))
                .installComponent(new InstalledComponent("LEAP-1A-001", "LEAP-1A", "ACTIVE"))
                .sendToMaintenance()
                .publishSyncEvent();

        AircraftModel a321 = aircraftModelRepository
                .findByModelName("A321neo")
                .orElseThrow();

        new AircraftHistorySimulator("G-X321", a321, LocalDate.of(2021, 1, 20), 5400.0, 4100.0)
                .configureSeating(new SeatingPack(220, "3-3"))
                .addFeature("Wi-Fi")
                .addFeature("Extra Legroom Rows")
                .addCertification(new AircraftCertification(
                        "EASA Airworthiness Certificate",
                        "SAFETY",
                        LocalDate.of(2022, 4, 12),
                        LocalDate.of(2025, 4, 12)))
                .installComponent(new InstalledComponent("PW1100G-001", "PW1100G", "ACTIVE"))
                .publishSyncEvent();

        AircraftModel b787 = aircraftModelRepository
                .findByModelName("787-9 Dreamliner")
                .orElseThrow();

        new AircraftHistorySimulator("TEST-003", b787, LocalDate.of(2022, 1, 1), 1000.0, 800.0)
                .configureSeating(new SeatingPack(300, "3-3-3"))
                .publishSyncEvent();

        new AircraftHistorySimulator("N789DL", b787, LocalDate.of(2019, 7, 30), 6000.0, 4500.0)
                .configureSeating(new SeatingPack(296, "3-3-3"))
                .addFeature("Lie-flat Business Class")
                .addFeature("WiFi")
                .addCertification(new AircraftCertification(
                        "FAA Long-haul Certification",
                        "OPERATIONAL",
                        LocalDate.of(2020, 5, 1),
                        LocalDate.of(2025, 5, 1)))
                .installComponent(new InstalledComponent("GEnx-1B-001", "GEnx-1B", "ACTIVE"))
                .publishSyncEvent();

        AircraftModel e195 = aircraftModelRepository
                .findByModelName("E195-E2")
                .orElseThrow();

        new AircraftHistorySimulator("TEST-001", e195, LocalDate.of(2022, 1, 1), 1000.0, 800.0)
                .publishSyncEvent();

        new AircraftHistorySimulator("PR-EMJ", e195, LocalDate.of(2022, 3, 11), 3200.0, 2100.0)
                .configureSeating(new SeatingPack(132, "2-2"))
                .addFeature("Wi-Fi")
                .addFeature("USB Charging")
                .addCertification(new AircraftCertification(
                        "FAA Long-haul Certification",
                        "OPERATIONAL",
                        LocalDate.of(2020, 5, 1),
                        LocalDate.of(2025, 5, 1)))
                .installComponent(new InstalledComponent("PW1900G-001", "PW1900G", "ACTIVE"))
                .sendAircraftInFlight()
                .publishSyncEvent();

        log.info("Finished seeding complete Aircraft Event Streams");
    }

    private class AircraftHistorySimulator {
        private final String registration;
        private int currentVersion = 1;
        private final AircraftModel model;
        private final LocalDate mfgDate;
        private Double totalOpHours;
        private Double totalFlightHours;
        private String currentStatus = "INACTIVE";

        public AircraftHistorySimulator(String registration, AircraftModel model, LocalDate mfgDate, Double opHours, Double flightHours) {
            this.registration = registration;
            this.model = model;
            this.mfgDate = mfgDate;
            this.totalOpHours = opHours;
            this.totalFlightHours = flightHours;
            
            Map<String, Object> payload = new HashMap<>();
            payload.put("model", model);
            payload.put("manufacturingDate", mfgDate.toString());
            payload.put("totalOperationalHours", opHours);
            payload.put("totalFlightHours", flightHours);
            payload.put("meanRange", 0.0);
            payload.put("status", currentStatus);
            append("AircraftRegistered", payload);
        }

        public AircraftHistorySimulator configureSeating(SeatingPack seatingPack) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("seatingPack", seatingPack);
            return append("AircraftSpecsUpdated", payload);
        }

        public AircraftHistorySimulator addFeature(String feature) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("feature", feature);
            return append("AircraftFeatureAdded", payload);
        }

        public AircraftHistorySimulator addCertification(AircraftCertification cert) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("certification", cert);
            return append("AircraftCertificationAdded", payload);
        }

        public AircraftHistorySimulator installComponent(InstalledComponent component) {
            Map<String, Object> payload = new HashMap<>();
            payload.put("component", component);
            return append("AircraftComponentInstalled", payload);
        }

        public AircraftHistorySimulator activateAircraft() {
            this.currentStatus = "AVAILABLE";
            Map<String, Object> payload = new HashMap<>();
            payload.put("status", this.currentStatus);
            return append("AircraftActivated", payload);
        }

        public AircraftHistorySimulator retireAircraft() {
            this.currentStatus = "INACTIVE";
            Map<String, Object> payload = new HashMap<>();
            payload.put("status", this.currentStatus);
            return append("AircraftRetired", payload);
        }

        public AircraftHistorySimulator sendToMaintenance() {
            this.currentStatus = "MAINTENANCE";
            Map<String, Object> payload = new HashMap<>();
            payload.put("status", this.currentStatus);
            return append("AircraftSentToMaintenance", payload);
        }

        public AircraftHistorySimulator sendAircraftInFlight() {
            this.currentStatus = "IN_FLIGHT";
            Map<String, Object> payload = new HashMap<>();
            payload.put("status", this.currentStatus);
            return append("AircraftSentInFlight", payload);
        }

        private AircraftHistorySimulator append(String eventType, Map<String, Object> payloadMap) {
            try {
                String json = objectMapper.writeValueAsString(payloadMap);
                eventStore.append(registration, currentVersion, eventType, json);
                currentVersion++;
                return this;
            } catch (JsonProcessingException e) {
                throw new RuntimeException("Falha ao serializar evento " + eventType + " no Bootstrap", e);
            }
        }

        public void publishSyncEvent() {
            AircraftSyncEvent syncEvent = new AircraftSyncEvent(
                    registration, model.getModelName(), currentStatus, mfgDate,
                    totalOpHours, totalFlightHours, 0.0, List.of()
            );
            rabbitTemplate.convertAndSend(RabbitMQConfig.AIRCRAFT_EXCHANGE_NAME, "aircraft.event.created", syncEvent);
        }

        private void appendCreationEvent(String registration, AircraftModel model, LocalDate mfgDate, Double opHours, Double flightHours) {
            Map<String, Object> eventPayload = new HashMap<>();
            eventPayload.put("model", model);
            eventPayload.put("manufacturingDate", mfgDate.toString());
            eventPayload.put("totalOperationalHours", opHours);
            eventPayload.put("totalFlightHours", flightHours);
            eventPayload.put("meanRange", 0.0);
            eventPayload.put("status", "INACTIVE");

            try {
                String payloadJson = objectMapper.writeValueAsString(eventPayload);
                eventStore.append(registration, 1, "AircraftRegistered", payloadJson);
                AircraftSyncEvent syncEvent = new AircraftSyncEvent(
                        registration, model.getModelName(), "INACTIVE", mfgDate, opHours, flightHours, 0.0, List.of()
                );
                rabbitTemplate.convertAndSend(RabbitMQConfig.AIRCRAFT_EXCHANGE_NAME, "aircraft.event.created", syncEvent);
            } catch (JsonProcessingException e) {
                throw new RuntimeException("Failed to serialize Bootstrap aircraft: " + registration, e);
            }
        }
    }
}
package com.sidis.aircraftservice.Aircraft.domain;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sidis.aircraftservice.AircraftCatalog.domain.AircraftModel;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

@JsonAutoDetect(fieldVisibility = JsonAutoDetect.Visibility.ANY)
@JsonIgnoreProperties(ignoreUnknown = true)
public class Aircraft {
    private static final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private String registrationNumber;
    private Integer version = 0;
    private AircraftModel model;
    private AircraftAvailability status;
    private LocalDate manufacturingDate;
    private Double totalOperationalHours;
    private Double totalFlightHours;
    private Double meanRange;
    private List<String> features = new ArrayList<>();
    private SeatingPack seatingPack;
    private List<InstalledComponent> components = new ArrayList<>();
    private List<AircraftCertification> certifications = new ArrayList<>();

    protected Aircraft() {}

    public Aircraft(String registrationNumber, AircraftModel model,LocalDate manufacturingDate,
                    Double totalOperationalHours, Double totalFlightHours) {
        this.registrationNumber = registrationNumber;
        this.model = model;
        this.manufacturingDate = manufacturingDate;
        this.totalOperationalHours = totalOperationalHours;
        this.totalFlightHours = totalFlightHours;
        this.meanRange=0.0;
        this.status = AircraftAvailability.INACTIVE;
    }

    public static Aircraft rehydrate(List<AircraftEvent> history) {
        Aircraft aircraft = new Aircraft();
        for (AircraftEvent event : history) {
            aircraft.apply(event);
        }
        return aircraft;
    }
    public static Aircraft rehydrate(AircraftSnapshot snapshot, List<AircraftEvent> posteriorEvents) {
        Aircraft aircraft;
        try {
            aircraft = objectMapper.readValue(snapshot.getPayload(), Aircraft.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize snapshot for aircraft " + snapshot.getAggregateId(), e);
        }
        for (AircraftEvent event : posteriorEvents) {
            aircraft.apply(event);
        }
        return aircraft;
    }
    private void apply(AircraftEvent event) {
        this.version = event.getVersion();
        this.registrationNumber = event.getAggregateId();

        try {
            JsonNode payload = AircraftEventUpcaster.upcast(event);
            switch (event.getEventType()) {
                case "AircraftRegistered":
                    if (payload.hasNonNull("model")) {
                        this.model = objectMapper.treeToValue(payload.get("model"), AircraftModel.class);
                    }
                    if (payload.hasNonNull("manufacturingDate")) {
                        this.manufacturingDate = LocalDate.parse(payload.get("manufacturingDate").asText());
                    }
                    if (payload.hasNonNull("totalOperationalHours")) {
                        this.totalOperationalHours = payload.get("totalOperationalHours").asDouble();
                    }
                    if (payload.hasNonNull("totalFlightHours")) {
                        this.totalFlightHours = payload.get("totalFlightHours").asDouble();
                    }
                    if (payload.hasNonNull("meanRange")) {
                        this.meanRange = payload.get("meanRange").asDouble();
                    }
                    if (payload.hasNonNull("status")) {
                        this.status = AircraftAvailability.valueOf(payload.get("status").asText());
                    } else if (this.status == null) {
                        this.status = AircraftAvailability.INACTIVE;
                    }
                    break;

                case "AircraftSentToMaintenance":
                    this.status = AircraftAvailability.MAINTENANCE;
                    break;
                case "AircraftActivated":
                    this.status = AircraftAvailability.AVAILABLE;
                    break;
                case "AircraftRetired":
                case "AircraftDeactivated":
                    this.status = AircraftAvailability.INACTIVE;
                    break;
                case "AircraftSentInFlight":
                    this.status = AircraftAvailability.IN_FLIGHT;
                    break;

                case "AircraftOperationalHoursUpdated":
                    this.totalOperationalHours += payload.get("additionalHours").asDouble();
                    break;
                case "AircraftFlightHoursUpdated":
                    this.totalFlightHours += payload.get("additionalHours").asDouble();
                    break;
                case "AircraftMeanRangeUpdated":
                    this.meanRange += payload.get("newMeanRange").asDouble();
                    break;

                case "AircraftComponentInstalled":
                    InstalledComponent newComponent = objectMapper.treeToValue(payload.get("component"), InstalledComponent.class);
                    this.components.add(newComponent);
                    break;
                case "AircraftComponentRemoved":
                    String serialToRemove = payload.get("serialNumber").asText();
                    this.components.removeIf(c -> c.getSerialNumber().equals(serialToRemove));
                    break;
                case "AircraftCertificationAdded":
                    AircraftCertification newCert = objectMapper.treeToValue(payload.get("certification"), AircraftCertification.class);
                    this.certifications.add(newCert);
                    break;
                case "AircraftFeatureAdded":
                    String feature = payload.get("feature").asText();
                    if (!this.features.contains(feature)) {
                        this.features.add(feature);
                    }
                    break;
                case "AircraftSpecsUpdated":
                    if (payload.hasNonNull("seatingPack")) {
                        this.seatingPack = objectMapper.treeToValue(payload.get("seatingPack"), SeatingPack.class);
                    }
                    if (payload.hasNonNull("meanRange")) {
                        this.meanRange = payload.get("meanRange").asDouble();
                    }
                    break;

                default:
                    throw new IllegalArgumentException("Unsupported aircraft event type: " + event.getEventType());
            }
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(
                    "Failed to deserialize payload for event " + event.getId() + " (type: " + event.getEventType() + ")",
                    e
            );
        }
    }

    public void sendToMaintenance() {
        this.status = AircraftAvailability.MAINTENANCE;
    }

    public void activateAircraft() {
        this.status = AircraftAvailability.AVAILABLE;
    }

    public void retireAircraft() {
        this.status = AircraftAvailability.INACTIVE;
    }

    public void sendAircraftInFlight() {
        this.status = AircraftAvailability.IN_FLIGHT;
    }

    public void installComponent(InstalledComponent component) {
        if (component == null) {
            throw new IllegalArgumentException(
                    "Component cannot be null"
            );
        }
        boolean alreadyInstalled = components.stream()
                .anyMatch(c ->
                        c.getSerialNumber()
                                .equals(component.getSerialNumber())
                );
        if (alreadyInstalled) {
            throw new IllegalStateException(
                    "Component already installed"
            );
        }
        components.add(component);
    }

    public void removeComponent(InstalledComponent component) {
        if (component == null) {
            throw new IllegalArgumentException(
                    "Component cannot be null"
            );
        }
        components.remove(component);
    }

    public void addCertification(AircraftCertification certification) {
        if (certification == null) {
            throw new IllegalArgumentException(
                    "Certification cannot be null"
            );
        }
        certifications.add(certification);
    }

    public void configureSeating(SeatingPack seatingPack) {
        if (seatingPack == null) {
            throw new IllegalArgumentException(
                    "Seating configuration cannot be null"
            );
        }
        this.seatingPack = seatingPack;
    }

    public void addFeature(String feature) {
        if (feature == null || feature.isBlank()) {
            throw new IllegalArgumentException(
                    "Feature cannot be empty"
            );
        }
        if (!features.contains(feature)) {
            features.add(feature);
        }
    }

    public void updateOperationalHours(Double additionalHours) {
        if (additionalHours == null || additionalHours <= 0) {
            throw new IllegalArgumentException(
                    "Hours must be positive"
            );
        }
        this.totalOperationalHours += additionalHours;
    }

    public void updateFlightHours(Double additionalHours) {
        if (additionalHours == null || additionalHours <= 0) {
            throw new IllegalArgumentException(
                    "Hours must be positive"
            );
        }

        this.totalFlightHours += additionalHours;
    }

    public boolean isReadyForFlight() {
        return status == AircraftAvailability.AVAILABLE
                && certifications.stream()
                .allMatch(AircraftCertification::isValid);
    }

    public List<InstalledComponent> getComponents() {
        return Collections.unmodifiableList(components);
    }

    public List<AircraftCertification> getCertifications() {
        return Collections.unmodifiableList(certifications);
    }

    public List<String> getFeatures() {
        return Collections.unmodifiableList(features);
    }

    public String getRegistrationNumber() {
        return registrationNumber;
    }

    public AircraftModel getModel() {
        return model;
    }

    public AircraftAvailability getStatus() {
        return status;
    }

    public LocalDate getManufacturingDate() {
        return manufacturingDate;
    }

    public Double getTotalOperationalHours() {
        return totalOperationalHours;
    }

    public Double getTotalFlightHours() {
        return totalFlightHours;
    }

    public Double getMeanRange() {
        return meanRange;
    }

    public SeatingPack getSeatingPack() {
        return seatingPack;
    }

    public void updateMeanRange(Double newMeanRange) {
        if(meanRange!=null){
            this.meanRange += newMeanRange;
        }else{
            throw new IllegalStateException(
                    "Range to update can not be null"
            );
        }
    }

    public Integer getVersion() {return this.version;}
}
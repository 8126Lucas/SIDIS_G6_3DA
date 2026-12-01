package com.sidis.aircraftservice.AircraftCatalog.domain;

import jakarta.persistence.Column;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.List;

import jakarta.persistence.*;

@Entity
@Table(name="aircraft_models_catalog")
public class AircraftModel {
    @Id
    @Column(nullable = false, unique = true)
    private String modelName;

    @ElementCollection
    @CollectionTable(
            name = "aircraft_images",
            joinColumns = @JoinColumn(name = "model_id")
    )
    @Column(name = "image_url")
    private List<String> modelImage;

    @Column(nullable = false)
    private String manufacturer;

    @Embedded
    private AircraftSpecs aircraftModelSpecs;

    protected AircraftModel() {}

    @JsonCreator
    public AircraftModel(@JsonProperty("modelName") String modelName,
                         @JsonProperty("manufacturer") String manufacturer,
                         @JsonProperty("aircraftModelSpecs") AircraftSpecs aircraftModelSpecs,
                         @JsonProperty("modelImage") List<String> modelImage) {
        this.modelName = modelName;
        this.manufacturer = manufacturer;
        this.aircraftModelSpecs = aircraftModelSpecs;
        this.modelImage = modelImage;
    }

    public String getModelName() {
        return modelName;
    }

    public String getManufacturer() {
        return manufacturer;
    }

    public AircraftSpecs getAircraftModelSpecs() {
        if(aircraftModelSpecs == null) {
            aircraftModelSpecs = new AircraftSpecs();
        }
        return aircraftModelSpecs;
    }

    public List<String> getModelImage() {
        if (modelImage == null) {
            modelImage = new ArrayList<>();
        }
        return modelImage;
    }

    public void changeManufacturer(String manufacturer) {
        this.manufacturer = manufacturer;
    }
}
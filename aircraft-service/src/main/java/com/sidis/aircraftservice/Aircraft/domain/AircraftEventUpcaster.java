package com.sidis.aircraftservice.Aircraft.domain;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

public class AircraftEventUpcaster {
    private static final ObjectMapper objectMapper = new ObjectMapper();

    public static JsonNode upcast(AircraftEvent event) throws JsonProcessingException {
        JsonNode root = objectMapper.readTree(event.getPayload());
        int schemaVersion = event.getSchemaVersion() != null ? event.getSchemaVersion() : 1;

        if ("AircraftRegistered".equals(event.getEventType()) && schemaVersion == 1 && root instanceof ObjectNode obj) {
            if (!obj.hasNonNull("meanRange")) {
                obj.put("meanRange", 0.0);
            }
            if (!obj.hasNonNull("status")) {
                obj.put("status", AircraftAvailability.INACTIVE.name());
            }
        }
        return root;
    }
}
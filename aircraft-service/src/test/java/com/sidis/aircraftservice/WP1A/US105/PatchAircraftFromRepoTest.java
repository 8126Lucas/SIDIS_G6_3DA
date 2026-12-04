package com.sidis.aircraftservice.WP1A.US105;

import com.sidis.aircraftservice.support.GatewayHttpTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Disabled;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class PatchAircraftFromRepoTest extends GatewayHttpTest {

    @Test void shouldChangeAircraftAvailability() throws Exception {
        String registration = createAircraft();

        authenticate("planner");
        var expected = get("/api/hangar/aircraft/" + registration).deepCopy();

        ((com.fasterxml.jackson.databind.node.ObjectNode) expected).put("status", "MAINTENANCE");

        authenticate("admin");
        expect(200, request("PATCH", "/api/hangar/aircraft/" + registration,
                Map.of("registrationNumber", registration, "availability", "MAINTENANCE")));
        assertEquals(expected, get("/api/hangar/aircraft/" + registration),
                "Changing availability must persist and preserve the other aircraft fields");
    }
}

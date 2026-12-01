package com.sidis.aircraftservice.WP1A.US101;

import com.sidis.aircraftservice.support.GatewayHttpTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Disabled;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class AddModelToRepoTest extends GatewayHttpTest {
    @Test void shouldPersistModelThroughHttp() throws Exception {
        String model = createModel();
        String registration = createAircraft(model);
        login("atcc", "atcc123");
        assertEquals(model, get("/api/hangar/aircraft/" + registration).path("modelName").asText());
    }
}

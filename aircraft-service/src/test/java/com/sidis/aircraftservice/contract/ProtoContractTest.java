package com.sidis.aircraftservice.contract;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ProtoContractTest {

    @Test
    void aircraftProtoIsTheSameInServerAndClient() throws IOException {
        assertEquals(definition("aircraft-service", "aircraft"), definition("maintenance-service", "aircraft"));
    }

    @Test
    void routeProtoIsTheSameInServerAndClient() throws IOException {
        assertEquals(definition("route-service", "route"), definition("aircraft-service", "route"));
    }

    private static String definition(String module, String proto) throws IOException {
        return Files.readString(Path.of("..", module, "src", "main", "proto", proto + ".proto"))
                .replaceAll("//[^\\n]*", "")
                .replaceAll("\\s+", "");
    }
}

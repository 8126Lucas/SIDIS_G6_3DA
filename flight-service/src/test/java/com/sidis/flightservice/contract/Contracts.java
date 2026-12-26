package com.sidis.flightservice.contract;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SpecVersion;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Acesso aos contratos partilhados em {@code /contracts}. */
public final class Contracts {

    private static final Path ROOT = Path.of("..", "contracts");
    private static final ObjectMapper JSON = new ObjectMapper();

    private Contracts() {
    }

    public static byte[] bytes(String file) throws IOException {
        return Files.readAllBytes(ROOT.resolve(file));
    }

    public static JsonNode read(String file) throws IOException {
        return JSON.readTree(bytes(file));
    }

    public static JsonNode json(byte[] body) throws IOException {
        return JSON.readTree(body);
    }

    public static void assertMatches(String schema, JsonNode document) throws IOException {
        var errors = schema(schema).validate(document);
        assertTrue(errors.isEmpty(), () -> schema + ": " + errors);
    }

    public static void assertViolates(String schema, JsonNode document) throws IOException {
        assertFalse(schema(schema).validate(document).isEmpty(), () -> schema + " aceitou " + document);
    }

    private static com.networknt.schema.JsonSchema schema(String file) throws IOException {
        return JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(read(file));
    }
}

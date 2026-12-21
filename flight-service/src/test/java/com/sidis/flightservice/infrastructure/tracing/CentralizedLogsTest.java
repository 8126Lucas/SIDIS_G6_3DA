package com.sidis.flightservice.infrastructure.tracing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.logs.LogRecordProcessor;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemoryLogRecordExporter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.actuate.autoconfigure.logging.OpenTelemetryLoggingAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.OpenTelemetryTracingAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ticket #60: cada linha de log sai em JSON na consola e é exportada por OTLP (para o Loki) com o trace em
 * curso e o MDC. Usa a configuração real do serviço ({@link OtlpLogExportConfig}, application.properties) com
 * um exportador em memória no lugar do Loki; a consola em JSON é a mesma que o docker-compose e o Helm ativam
 * com LOGGING_STRUCTURED_FORMAT_CONSOLE=ecs.
 */
@SpringBootTest(classes = CentralizedLogsTest.LogsTestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "management.otlp.tracing.export.enabled=false",
                "logging.structured.format.console=ecs"
        })
@AutoConfigureObservability(metrics = false)
@ExtendWith(OutputCaptureExtension.class)
class CentralizedLogsTest {

    private static final Logger log = LoggerFactory.getLogger(CentralizedLogsTest.class);
    private static final InMemoryLogRecordExporter EXPORTED = InMemoryLogRecordExporter.create();

    @Autowired
    private Tracer tracer;

    @Test
    void logRecordCarriesTraceSagaIdAndServiceName(CapturedOutput output) throws Exception {
        EXPORTED.reset();
        String message = "SFO step done " + System.nanoTime();

        Span span = tracer.nextSpan().name("sfo-step").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(span)) {
            MDC.put("sagaId", "saga-123");
            log.info(message);
        } finally {
            MDC.remove("sagaId");
            span.end();
        }

        // 1) OTLP (o que chega ao Loki): trace_id do span, sagaId do MDC e service.name -> label service_name
        LogRecordData record = exportedRecord(message);
        assertEquals(span.context().traceId(), record.getSpanContext().getTraceId());
        assertEquals(span.context().spanId(), record.getSpanContext().getSpanId());
        assertEquals("saga-123", record.getAttributes().get(AttributeKey.stringKey("sagaId")));
        assertEquals("flight-service", record.getResource().getAttribute(AttributeKey.stringKey("service.name")));

        // 2) consola em JSON (docker logs / kubectl logs) com traceId e spanId
        JsonNode json = jsonLine(output, message);
        assertEquals(span.context().traceId(), json.path("traceId").asText(), json.toString());
        assertEquals(span.context().spanId(), json.path("spanId").asText(), json.toString());
        assertEquals("saga-123", json.path("sagaId").asText(), json.toString());
    }

    private static LogRecordData exportedRecord(String message) {
        List<LogRecordData> matches = EXPORTED.getFinishedLogRecordItems().stream()
                .filter(r -> message.equals(r.getBodyValue() == null ? null : r.getBodyValue().asString()))
                .toList();
        assertEquals(1, matches.size(), "a linha de log não foi exportada por OTLP");
        return matches.get(0);
    }

    private static JsonNode jsonLine(CapturedOutput output, String message) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        for (String line : output.getOut().split("\\R")) {
            if (line.startsWith("{") && line.contains(message)) {
                return mapper.readTree(line);
            }
        }
        assertFalse(true, "nenhuma linha JSON na consola com a mensagem: " + message);
        return null;
    }

    @SpringBootConfiguration
    @ImportAutoConfiguration({
            ObservationAutoConfiguration.class,
            MicrometerTracingAutoConfiguration.class,
            org.springframework.boot.actuate.autoconfigure.opentelemetry.OpenTelemetryAutoConfiguration.class,
            OpenTelemetryTracingAutoConfiguration.class,
            OpenTelemetryLoggingAutoConfiguration.class
    })
    @Import(OtlpLogExportConfig.class)
    static class LogsTestApp {
        /** No lugar do exportador OTLP para o Loki. */
        @Bean
        LogRecordProcessor inMemoryLogs() {
            return SimpleLogRecordProcessor.create(EXPORTED);
        }
    }
}

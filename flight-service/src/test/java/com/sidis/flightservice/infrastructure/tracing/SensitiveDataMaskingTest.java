package com.sidis.flightservice.infrastructure.tracing;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Value;
import io.opentelemetry.api.common.ValueType;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.data.Body;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemoryLogRecordExporter;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.actuate.autoconfigure.logging.OpenTelemetryLoggingAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.logging.otlp.OtlpLoggingAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.OpenTelemetryTracingAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.otlp.OtlpTracingAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * Ticket #60 (RGPD): headers Authorization, JWTs em claro, passwords e client secrets nunca chegam ao Loki
 * nem aos atributos dos spans no Jaeger. Testa as regras do {@link SensitiveDataMasker}, os exportadores
 * de {@link TelemetryMaskingConfig} e que os exportadores OTLP reais do Spring Boot ficam embrulhados.
 */
@SpringBootTest(classes = SensitiveDataMaskingTest.MaskingTestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE)
@AutoConfigureObservability(metrics = false)
class SensitiveDataMaskingTest {

    /**
     * JWT falso com o formato de um token do Keycloak (header.payload.assinatura em base64url), montado em
     * runtime para o gitleaks (secret-scan do CI) não o tomar por um token real.
     */
    private static final String JWT = String.join(".", "eyJhbGciOiJSUzI1NiJ9", "eyJzdWIiOiJwbGFubmVyIn0", "c2lnbmF0dXJlLWJ5dGVz");

    @Autowired
    private ApplicationContext context;

    @Test
    void maskerRemovesCredentialsAndKeepsTheRest() {
        assertEquals("Authorization: Bearer [REDACTED]", SensitiveDataMasker.mask("Authorization: Bearer " + JWT));
        assertEquals("Authorization: Basic [REDACTED]", SensitiveDataMasker.mask("Authorization: Basic Zmxp:c2VjcmV0"));
        assertEquals("token [REDACTED] rejected", SensitiveDataMasker.mask("token " + JWT + " rejected"));
        assertEquals("grant_type=client_credentials&client_secret=[REDACTED]&scope=openid",
                SensitiveDataMasker.mask("grant_type=client_credentials&client_secret=s3cr3t&scope=openid"));
        assertEquals("/api/hangar/aircraft?access_token=[REDACTED]&model=A320",
                SensitiveDataMasker.mask("/api/hangar/aircraft?access_token=" + JWT + "&model=A320"));
        assertEquals("{\"username\":\"planner\",\"password\":\"[REDACTED]\"}",
                SensitiveDataMasker.mask("{\"username\":\"planner\",\"password\":\"ci-planner\"}"));
        // as mesmas chaves que KEY_VALUE também em campos JSON
        assertEquals("{\"pwd\":\"[REDACTED]\",\"api_key\":\"[REDACTED]\",\"apiKey\":\"[REDACTED]\"}",
                SensitiveDataMasker.mask("{\"pwd\":\"x1\",\"api_key\":\"k1\",\"apiKey\":\"k2\"}"));
        // sem credenciais, o texto fica igual (incluindo o identificador técnico do utilizador)
        String plain = "HTTP GET /api/hangar/aircraft/D-ABXA -> 200 (12 ms) principal=planner";
        assertEquals(plain, SensitiveDataMasker.mask(plain));
    }

    @Test
    void exportedLogsHaveNoCredentialsInBodyOrAttributes() {
        // o exportador em memória apaga o que guardou quando o provider fecha: ler antes de fechar
        InMemoryLogRecordExporter memory = InMemoryLogRecordExporter.create();
        SdkLoggerProvider provider = SdkLoggerProvider.builder()
                .addLogRecordProcessor(SimpleLogRecordProcessor.create(
                        new TelemetryMaskingConfig.MaskingLogRecordExporter(memory)))
                .build();
        provider.get("test").logRecordBuilder()
                .setBody("Keycloak rejected client_secret=s3cr3t with Bearer " + JWT)
                .setAttribute(AttributeKey.stringKey("sagaId"), "saga-123")
                .setAttribute(AttributeKey.stringKey("exception.message"), "invalid token " + JWT)
                .emit();
        List<LogRecordData> exported = memory.getFinishedLogRecordItems();
        provider.close();

        assertEquals(1, exported.size());
        LogRecordData record = exported.get(0);
        String body = record.getBodyValue().asString();
        assertEquals("Keycloak rejected client_secret=[REDACTED] with Bearer [REDACTED]", body);
        assertEquals("invalid token [REDACTED]", record.getAttributes().get(AttributeKey.stringKey("exception.message")));
        assertEquals("saga-123", record.getAttributes().get(AttributeKey.stringKey("sagaId")));
    }

    @Test
    @SuppressWarnings("deprecation") // getBody() é deprecated no SDK, mas o exportador OTLP ainda o pode chamar
    void logWithANonStringBodyIsExportedUnchanged() {
        InMemoryLogRecordExporter memory = InMemoryLogRecordExporter.create();
        SdkLoggerProvider provider = SdkLoggerProvider.builder()
                .addLogRecordProcessor(SimpleLogRecordProcessor.create(
                        new TelemetryMaskingConfig.MaskingLogRecordExporter(memory)))
                .build();
        provider.get("test").logRecordBuilder().setBody(Value.of(42L)).emit();
        provider.get("test").logRecordBuilder().emit(); // sem body
        List<LogRecordData> exported = memory.getFinishedLogRecordItems();
        provider.close();

        assertEquals(2, exported.size());
        LogRecordData numeric = exported.get(0);
        assertEquals(ValueType.LONG, numeric.getBodyValue().getType());
        assertEquals(42L, numeric.getBodyValue().getValue());
        // antes, getBody() chamava asString() num valor que não é texto
        assertEquals(numeric.getBodyValue().asString(), numeric.getBody().asString());
        assertEquals(Body.Type.EMPTY, exported.get(1).getBody().getType());
    }

    @Test
    void exportedSpansHaveNoCredentialsInAttributesEventsOrStatus() {
        InMemorySpanExporter memory = InMemorySpanExporter.create();
        SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(new TelemetryMaskingConfig.MaskingSpanExporter(memory)))
                .build();
        Span original = provider.get("test").spanBuilder("http get").startSpan();
        original.setAttribute("http.url", "https://gateway/api/flights?access_token=" + JWT);
        original.setAttribute("http.method", "GET");
        original.recordException(new IllegalStateException("Authorization: Bearer " + JWT));
        original.setStatus(io.opentelemetry.api.trace.StatusCode.ERROR, "password=ci-admin refused");
        original.end();
        List<SpanData> exported = memory.getFinishedSpanItems();
        provider.close();

        assertEquals(1, exported.size());
        SpanData span = exported.get(0);
        assertEquals("https://gateway/api/flights?access_token=[REDACTED]",
                span.getAttributes().get(AttributeKey.stringKey("http.url")));
        assertEquals("GET", span.getAttributes().get(AttributeKey.stringKey("http.method")));
        assertEquals("password=[REDACTED] refused", span.getStatus().getDescription());
        String exception = span.getEvents().get(0).getAttributes().get(AttributeKey.stringKey("exception.message"));
        assertEquals("Authorization: Bearer [REDACTED]", exception);
        String stacktrace = span.getEvents().get(0).getAttributes().get(AttributeKey.stringKey("exception.stacktrace"));
        assertFalse(stacktrace.contains(JWT), "o stacktrace do evento de exceção ainda tem o JWT");
    }

    @Test
    void springBootOtlpExportersAreWrapped() {
        List<SpanExporter> spanExporters = context.getBeanProvider(SpanExporter.class).orderedStream().toList();
        List<LogRecordExporter> logExporters = context.getBeanProvider(LogRecordExporter.class).orderedStream().toList();
        assertFalse(spanExporters.isEmpty(), "o exportador OTLP de spans não foi criado");
        assertFalse(logExporters.isEmpty(), "o exportador OTLP de logs não foi criado");
        spanExporters.forEach(e -> assertInstanceOf(TelemetryMaskingConfig.MaskingSpanExporter.class, e));
        logExporters.forEach(e -> assertInstanceOf(TelemetryMaskingConfig.MaskingLogRecordExporter.class, e));
    }

    /** Os auto-configs OTLP reais (endpoints de application.properties), sem enviar nada para a rede. */
    @SpringBootConfiguration
    @ImportAutoConfiguration({
            ObservationAutoConfiguration.class,
            MicrometerTracingAutoConfiguration.class,
            org.springframework.boot.actuate.autoconfigure.opentelemetry.OpenTelemetryAutoConfiguration.class,
            OpenTelemetryTracingAutoConfiguration.class,
            OtlpTracingAutoConfiguration.class,
            OpenTelemetryLoggingAutoConfiguration.class,
            OtlpLoggingAutoConfiguration.class
    })
    @Import(TelemetryMaskingConfig.class)
    static class MaskingTestApp {
    }
}

package com.sidis.flightservice.infrastructure.tracing;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SdkTracerProviderBuilder;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.OpenTelemetryTracingAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.SdkTracerProviderBuilderCustomizer;
import org.springframework.boot.actuate.autoconfigure.tracing.otlp.OtlpTracingAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Ticket #60: um erro que se repete em ciclo (ex.: mensagem do RabbitMQ reentregue sem fim) não pode encher
 * a memória do Jaeger. Testa os dois limites de {@link TraceVolumeLimitConfig}: o stack trace cortado e o
 * nº máximo de spans exportados por trace.
 */
@AutoConfigureObservability
@SpringBootTest(classes = TraceVolumeLimitTest.LimitTestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE)
class TraceVolumeLimitTest {

    private static final AttributeKey<String> STACKTRACE = AttributeKey.stringKey("exception.stacktrace");

    @Autowired
    private ApplicationContext context;

    @Test
    void longStackTraceIsTruncated() {
        InMemorySpanExporter exported = InMemorySpanExporter.create();
        SdkTracerProviderBuilder builder = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(exported));
        // os customizers registados no contexto, como o Spring Boot os aplica ao SdkTracerProvider real
        context.getBeanProvider(SdkTracerProviderBuilderCustomizer.class).orderedStream()
                .forEach(c -> c.customize(builder));

        try (SdkTracerProvider provider = builder.build()) {
            Span span = provider.get("test").spanBuilder("projection").startSpan();
            span.recordException(deepException(500));
            span.setAttribute("big", "x".repeat(10_000));
            span.end();

            // ler antes de fechar o provider: o shutdown do InMemorySpanExporter apaga o que guardou
            SpanData exportedSpan = exported.getFinishedSpanItems().get(0);
            EventData exception = exportedSpan.getEvents().get(0);
            String stackTrace = exception.getAttributes().get(STACKTRACE);
            assertEquals(TraceVolumeLimitConfig.MAX_ATTRIBUTE_LENGTH, stackTrace.length());
            assertTrue(stackTrace.startsWith(IllegalStateException.class.getName() + ": Redis indisponível"),
                    "o início do stack trace (mensagem do erro) tem de ficar");
            assertEquals(TraceVolumeLimitConfig.MAX_ATTRIBUTE_LENGTH,
                    exportedSpan.getAttributes().get(AttributeKey.stringKey("big")).length());
        }
    }

    @Test
    void loopingTraceStopsAtTheLimitAndOtherTracesAreNotAffected() {
        InMemorySpanExporter exported = InMemorySpanExporter.create();
        SpanExporter limited = new TraceVolumeLimitConfig.SpansPerTraceLimitingExporter(exported, 100, 1_000);

        try (SdkTracerProvider provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(limited)).build()) {
            Tracer tracer = provider.get("test");
            Span parent = tracer.spanBuilder("message-published").startSpan();
            try (Scope ignored = parent.makeCurrent()) {
                // 300 reentregas da mesma mensagem: todas no trace da mensagem
                for (int i = 0; i < 300; i++) {
                    tracer.spanBuilder("redelivery " + i).startSpan().end();
                }
            }
            parent.end();
            Span other = tracer.spanBuilder("normal request").setNoParent().startSpan();
            other.end();

            Set<String> traces = exported.getFinishedSpanItems().stream()
                    .map(SpanData::getTraceId).collect(Collectors.toSet());
            List<SpanData> looping = exported.getFinishedSpanItems().stream()
                    .filter(s -> s.getTraceId().equals(parent.getSpanContext().getTraceId())).toList();
            assertEquals(100, looping.size());
            assertEquals(2, traces.size(), "o outro trace continua a ser exportado");
            assertTrue(traces.contains(other.getSpanContext().getTraceId()));
        }
    }

    @Test
    void springBootOtlpExporterIsLimitedThenMasked() {
        // ordem fixa pelos BeanPostProcessors (Ordered): limite (por fora) -> mascaramento -> OTLP do Spring Boot,
        // seja qual for a ordem do @Import abaixo
        List<SpanExporter> spanExporters = context.getBeanProvider(SpanExporter.class).orderedStream().toList();
        assertFalse(spanExporters.isEmpty(), "o exportador OTLP de spans não foi criado");
        for (SpanExporter exporter : spanExporters) {
            var limited = assertInstanceOf(TraceVolumeLimitConfig.SpansPerTraceLimitingExporter.class, exporter);
            var masked = assertInstanceOf(TelemetryMaskingConfig.MaskingSpanExporter.class, limited.delegate());
            assertInstanceOf(OtlpHttpSpanExporter.class, masked.delegate());
        }
    }

    /** Exceção com um stack trace muito comprido, como o de uma falha dentro de um listener do RabbitMQ. */
    private static IllegalStateException deepException(int depth) {
        return depth == 0 ? new IllegalStateException("Redis indisponível") : deepException(depth - 1);
    }

    /** Os auto-configs OTLP reais (endpoint de application.properties), sem enviar nada para a rede. */
    @SpringBootConfiguration
    @ImportAutoConfiguration({
            ObservationAutoConfiguration.class,
            MicrometerTracingAutoConfiguration.class,
            org.springframework.boot.actuate.autoconfigure.opentelemetry.OpenTelemetryAutoConfiguration.class,
            OpenTelemetryTracingAutoConfiguration.class,
            OtlpTracingAutoConfiguration.class
    })
    @Import({TraceVolumeLimitConfig.class, TelemetryMaskingConfig.class}) // ao contrário da ordem final, de propósito
    static class LimitTestApp {
    }
}

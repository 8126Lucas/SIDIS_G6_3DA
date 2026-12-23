package com.sidis.airportservice.Airport.infrastructure.tracing;

import io.opentelemetry.api.common.Value;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.data.Body;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.trace.data.DelegatingSpanData;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.data.StatusData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.ValueType;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.Collection;
import java.util.List;

/**
 * RGPD (ticket #60): todos os spans e logs exportados por OTLP (para o Jaeger e o Loki) passam pelo
 * {@link SensitiveDataMasker}. Os exportadores do Spring Boot são embrulhados à saída: o mascaramento
 * cobre o texto do log, os atributos (incluindo o MDC), a descrição do status e os eventos de exceção.
 */
@Configuration(proxyBeanMethods = false)
public class TelemetryMaskingConfig {

    /**
     * Ordem dos BeanPostProcessors que embrulham o SpanExporter: primeiro este (fica por dentro), depois o
     * {@link TraceVolumeLimitConfig} (fica por fora). Fixa a cadeia limite -> mascaramento -> OTLP, sem
     * depender da ordem em que o Spring encontra as classes.
     */
    public static final int ORDER = Ordered.LOWEST_PRECEDENCE - 20;

    @Bean
    static MaskingPostProcessor telemetryMaskingPostProcessor() {
        return new MaskingPostProcessor();
    }

    /** O tipo concreto no @Bean é o que deixa o Spring ver o Ordered antes de criar o bean. */
    static final class MaskingPostProcessor implements BeanPostProcessor, Ordered {
        @Override
        public int getOrder() {
            return ORDER;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (bean instanceof SpanExporter exporter && !(bean instanceof MaskingSpanExporter)) {
                return new MaskingSpanExporter(exporter);
            }
            if (bean instanceof LogRecordExporter exporter && !(bean instanceof MaskingLogRecordExporter)) {
                return new MaskingLogRecordExporter(exporter);
            }
            return bean;
        }
    }

    /** Exportador de spans que mascara cada span antes de o entregar ao exportador real. */
    public static final class MaskingSpanExporter implements SpanExporter {
        private final SpanExporter delegate;

        public MaskingSpanExporter(SpanExporter delegate) {
            this.delegate = delegate;
        }

        /** O exportador embrulhado (para testes). */
        public SpanExporter delegate() {
            return delegate;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            return delegate.export(spans.stream().<SpanData>map(MaskedSpanData::new).toList());
        }

        @Override
        public CompletableResultCode flush() {
            return delegate.flush();
        }

        @Override
        public CompletableResultCode shutdown() {
            return delegate.shutdown();
        }
    }

    private static final class MaskedSpanData extends DelegatingSpanData {
        private final Attributes attributes;
        private final List<EventData> events;
        private final StatusData status;

        MaskedSpanData(SpanData span) {
            super(span);
            this.attributes = SensitiveDataMasker.mask(span.getAttributes());
            this.events = span.getEvents().stream()
                    .map(e -> EventData.create(e.getEpochNanos(), e.getName(),
                            SensitiveDataMasker.mask(e.getAttributes()), e.getTotalAttributeCount()))
                    .toList();
            StatusData original = span.getStatus();
            this.status = StatusData.create(original.getStatusCode(), SensitiveDataMasker.mask(original.getDescription()));
        }

        @Override
        public Attributes getAttributes() {
            return attributes;
        }

        @Override
        public List<EventData> getEvents() {
            return events;
        }

        @Override
        public StatusData getStatus() {
            return status;
        }
    }

    /** Exportador de logs que mascara o texto e os atributos de cada registo antes de o entregar ao real. */
    public static final class MaskingLogRecordExporter implements LogRecordExporter {
        private final LogRecordExporter delegate;

        public MaskingLogRecordExporter(LogRecordExporter delegate) {
            this.delegate = delegate;
        }

        @Override
        public CompletableResultCode export(Collection<LogRecordData> logs) {
            return delegate.export(logs.stream().map(MaskingLogRecordExporter::masked).toList());
        }

        @Override
        public CompletableResultCode flush() {
            return delegate.flush();
        }

        @Override
        public CompletableResultCode shutdown() {
            return delegate.shutdown();
        }

        /** LogRecordData é uma interface sem implementação "delegating" no SDK: um proxy troca só o que mascara. */
        static LogRecordData masked(LogRecordData log) {
            Value<?> body = log.getBodyValue();
            Value<?> maskedBody = body != null && body.getType() == ValueType.STRING
                    ? Value.of(SensitiveDataMasker.mask(body.asString())) : body;
            Attributes maskedAttributes = SensitiveDataMasker.mask(log.getAttributes());
            return (LogRecordData) Proxy.newProxyInstance(LogRecordData.class.getClassLoader(),
                    new Class<?>[]{LogRecordData.class}, (proxy, method, args) -> switch (method.getName()) {
                        case "getBodyValue" -> maskedBody;
                        case "getBody" -> maskedBody != null && maskedBody.getType() == ValueType.STRING
                                ? Body.string(maskedBody.asString()) : log.getBody();
                        case "getAttributes" -> maskedAttributes;
                        default -> invoke(method, log, args);
                    });
        }

        private static Object invoke(java.lang.reflect.Method method, Object target, Object[] args) throws Throwable {
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }
    }
}

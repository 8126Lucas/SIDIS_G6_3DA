package com.sidis.airportservice.Airport.infrastructure.tracing;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SpanLimits;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.actuate.autoconfigure.tracing.SdkTracerProviderBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Limites de volume dos traces (ticket #60): protegem o Jaeger (memória) quando um erro se repete em ciclo.
 * <p>
 * Exemplo real: uma mensagem do RabbitMQ que falha sempre é reentregue sem fim; cada tentativa gera um span
 * com o stack trace, todos no mesmo trace, e o Jaeger acaba sem memória. Dois limites:
 * <ul>
 *   <li>o texto de cada atributo (incluindo o stack trace dos eventos de exceção) é cortado a
 *       {@link #MAX_ATTRIBUTE_LENGTH} caracteres;</li>
 *   <li>cada instância exporta no máximo {@link #MAX_SPANS_PER_TRACE} spans por trace; os seguintes são
 *       descartados (com um aviso no log, uma vez por trace).</li>
 * </ul>
 */
@Configuration(proxyBeanMethods = false)
public class TraceVolumeLimitConfig {

    /** Chega para a mensagem e as primeiras linhas do stack trace. */
    static final int MAX_ATTRIBUTE_LENGTH = 4096;

    /** Um pedido normal fica muito abaixo (dezenas de spans por instância). */
    static final int MAX_SPANS_PER_TRACE = 100;

    /** Nº de traces recentes cujos spans são contados (os menos usados saem primeiro). */
    static final int TRACKED_TRACES = 10_000;

    @Bean
    SdkTracerProviderBuilderCustomizer spanLimitsCustomizer() {
        return builder -> builder.setSpanLimits(SpanLimits.builder()
                .setMaxAttributeValueLength(MAX_ATTRIBUTE_LENGTH)
                .build());
    }

    /**
     * Corre depois do BeanPostProcessor de {@link TelemetryMaskingConfig}: este exportador fica por fora, e os
     * spans acima do limite são descartados antes de serem mascarados.
     */
    public static final int ORDER = TelemetryMaskingConfig.ORDER + 10;

    @Bean
    static VolumeLimitPostProcessor traceVolumeLimitPostProcessor() {
        return new VolumeLimitPostProcessor();
    }

    /** O tipo concreto no @Bean é o que deixa o Spring ver o Ordered antes de criar o bean. */
    static final class VolumeLimitPostProcessor implements BeanPostProcessor, Ordered {
        @Override
        public int getOrder() {
            return ORDER;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            if (bean instanceof SpanExporter exporter && !(bean instanceof SpansPerTraceLimitingExporter)) {
                return new SpansPerTraceLimitingExporter(exporter, MAX_SPANS_PER_TRACE, TRACKED_TRACES);
            }
            return bean;
        }
    }

    /** Exportador que deixa passar no máximo {@code maxSpansPerTrace} spans de cada trace. */
    public static final class SpansPerTraceLimitingExporter implements SpanExporter {
        private static final Logger log = LoggerFactory.getLogger(SpansPerTraceLimitingExporter.class);

        private final SpanExporter delegate;
        private final int maxSpansPerTrace;
        private final Map<String, Integer> exportedPerTrace;

        public SpansPerTraceLimitingExporter(SpanExporter delegate, int maxSpansPerTrace, int trackedTraces) {
            this.delegate = delegate;
            this.maxSpansPerTrace = maxSpansPerTrace;
            this.exportedPerTrace = new LinkedHashMap<>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                    return size() > trackedTraces;
                }
            };
        }

        /** O exportador embrulhado (para testes). */
        public SpanExporter delegate() {
            return delegate;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            List<SpanData> allowed = new ArrayList<>(spans.size());
            synchronized (exportedPerTrace) {
                for (SpanData span : spans) {
                    String traceId = span.getTraceId();
                    // pára de contar logo depois do limite (um trace em ciclo não chega a overflow)
                    int count = exportedPerTrace.merge(traceId, 1,
                            (current, one) -> Math.min(current + one, maxSpansPerTrace + 2));
                    if (count <= maxSpansPerTrace) {
                        allowed.add(span);
                    } else if (count == maxSpansPerTrace + 1) {
                        log.warn("Trace {} passou {} spans nesta instância; os spans seguintes deste trace não são exportados",
                                traceId, maxSpansPerTrace);
                    }
                }
            }
            return allowed.isEmpty() ? CompletableResultCode.ofSuccess() : delegate.export(allowed);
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
}

package com.sidis.airportservice.Airport.infrastructure.tracing;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.instrumentation.logback.appender.v1_0.OpenTelemetryAppender;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

/**
 * Logs centralizados (ticket #60): liga o Logback ao OpenTelemetry, que exporta cada linha de log por OTLP
 * para o Loki ({@code management.otlp.logging.endpoint}). Cada registo leva o {@code trace_id}/{@code span_id}
 * do span em curso (para saltar do log para o trace no Grafana) e, como atributos, só as chaves do MDC
 * aprovadas em {@link #EXPORTED_MDC_KEYS} (hoje o {@code sagaId} da SFO). Lista fechada de propósito (RGPD):
 * um dado novo posto no MDC não sai do serviço sem ser acrescentado aqui.
 *
 * <p>O appender é acrescentado por código, e não num logback-spring.xml, para a consola continuar a ser
 * configurada pelo Spring Boot (texto no perfil test, JSON com {@code LOGGING_STRUCTURED_FORMAT_CONSOLE}).</p>
 */
@Component
public class OtlpLogExportConfig implements SmartInitializingSingleton {

    static final String APPENDER_NAME = "OTEL";
    /** Chaves do MDC enviadas ao Loki (separadas por vírgulas); traceId/spanId já seguem como trace_id/span_id. */
    static final String EXPORTED_MDC_KEYS = "sagaId";

    private final OpenTelemetry openTelemetry;

    public OtlpLogExportConfig(OpenTelemetry openTelemetry) {
        this.openTelemetry = openTelemetry;
    }

    @Override
    public void afterSingletonsInstantiated() {
        if (!(LoggerFactory.getILoggerFactory() instanceof LoggerContext context)) {
            return;
        }
        Logger root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        if (root.getAppender(APPENDER_NAME) != null) {
            return;
        }
        OpenTelemetryAppender appender = new OpenTelemetryAppender();
        appender.setName(APPENDER_NAME);
        appender.setContext(context);
        appender.setCaptureMdcAttributes(EXPORTED_MDC_KEYS);
        appender.setOpenTelemetry(openTelemetry);
        appender.start();
        root.addAppender(appender);
    }
}

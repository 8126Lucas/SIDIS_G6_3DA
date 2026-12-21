package com.sidis.flightservice.infrastructure.tracing;

import com.sidis.flightservice.Flight.infrastructure.client.GlobalRestClientConfig;
import com.sidis.flightservice.Flight.infrastructure.security.ServiceTokenProvider;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AnonymousQueue;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.observation.web.client.HttpClientObservationsAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.observation.web.servlet.WebMvcObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.OpenTelemetryTracingAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.jackson.JacksonAutoConfiguration;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.autoconfigure.web.client.RestClientAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * Ticket #60: o contexto do trace segue do pedido HTTP para a chamada REST interna e para o consumer AMQP.
 *
 * <p>Usa a configuração real do serviço (application.properties com observation ativa no RabbitTemplate
 * e nos listeners, e o RestClient de {@link GlobalRestClientConfig}) e o broker do perfil test
 * (localhost:5672, o mesmo do job java-tests do CI). A fila é anónima e apagada no fim.
 * A exportação para o Jaeger fica desligada: aqui só interessa a propagação.
 * {@code @AutoConfigureObservability} é necessário porque o Spring Boot desliga o tracing nos testes.</p>
 */
@AutoConfigureObservability(metrics = false)
@SpringBootTest(classes = TracingPropagationTest.TracingTestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "management.otlp.tracing.export.enabled=false")
@ActiveProfiles("test")
class TracingPropagationTest {

    /** Trace "externo" que entra pelo pedido HTTP (formato W3C traceparent). */
    private static final String TRACE_ID = "4bf92f3577b34da6a3ce929d0e0e4736";
    private static final String TRACEPARENT = "00-" + TRACE_ID + "-00f067aa0ba902b7-01";

    @LocalServerPort
    private int port;

    @Autowired
    private TraceProbe probe;

    @MockitoBean
    private ServiceTokenProvider serviceTokens;

    @BeforeEach
    void setUp() {
        when(serviceTokens.token()).thenReturn("test-service-token");
        probe.reset();
    }

    @Test
    void sameTraceIdInHttpRequestInternalRestCallAndAmqpConsumer() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/trace/start"))
                        .header("traceparent", TRACEPARENT)
                        .timeout(Duration.ofSeconds(10))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        // o controller continuou o trace recebido
        assertEquals(TRACE_ID, probe.controllerTraceId);
        // a chamada REST interna (RestClient do serviço) levou o traceparent e o servidor continuou o trace
        assertNotNull(probe.downstreamTraceparent, "o RestClient não enviou o header traceparent");
        assertTrue(probe.downstreamTraceparent.startsWith("00-" + TRACE_ID + "-"), probe.downstreamTraceparent);
        assertEquals(TRACE_ID, probe.downstreamTraceId);

        // o consumer AMQP recebeu o traceparent nos headers e corre dentro do mesmo trace
        String consumerTraceId = probe.consumerTraceId.get(15, TimeUnit.SECONDS);
        assertNotNull(probe.amqpTraceparent, "a mensagem AMQP não levou o header traceparent");
        assertTrue(probe.amqpTraceparent.startsWith("00-" + TRACE_ID + "-"), probe.amqpTraceparent);
        assertEquals(TRACE_ID, consumerTraceId);
    }

    /** Guarda o que cada ponto do fluxo viu. */
    static class TraceProbe {
        volatile String controllerTraceId;
        volatile String downstreamTraceparent;
        volatile String downstreamTraceId;
        volatile String amqpTraceparent;
        volatile CompletableFuture<String> consumerTraceId = new CompletableFuture<>();

        void reset() {
            controllerTraceId = null;
            downstreamTraceparent = null;
            downstreamTraceId = null;
            amqpTraceparent = null;
            consumerTraceId = new CompletableFuture<>();
        }
    }

    @RestController
    static class TraceController {
        private final RestClient.Builder serviceRestClient;
        private final RabbitTemplate rabbitTemplate;
        private final Queue tracingTestQueue;
        private final Tracer tracer;
        private final TraceProbe probe;
        private final Environment environment;

        TraceController(RestClient.Builder serviceRestClient, RabbitTemplate rabbitTemplate, Queue tracingTestQueue,
                        Tracer tracer, TraceProbe probe, Environment environment) {
            this.serviceRestClient = serviceRestClient;
            this.rabbitTemplate = rabbitTemplate;
            this.tracingTestQueue = tracingTestQueue;
            this.tracer = tracer;
            this.probe = probe;
            this.environment = environment;
        }

        @GetMapping("/trace/start")
        String start() {
            probe.controllerTraceId = currentTraceId();
            serviceRestClient.build().get()
                    .uri("http://localhost:" + environment.getProperty("local.server.port") + "/trace/downstream")
                    .retrieve()
                    .toBodilessEntity();
            rabbitTemplate.convertAndSend("", tracingTestQueue.getName(), "ping");
            return "ok";
        }

        @GetMapping("/trace/downstream")
        void downstream(@RequestHeader(name = "traceparent", required = false) String traceparent) {
            probe.downstreamTraceparent = traceparent;
            probe.downstreamTraceId = currentTraceId();
        }

        @RabbitListener(queues = "#{tracingTestQueue.name}")
        void consume(Message message) {
            probe.amqpTraceparent = message.getMessageProperties().getHeader("traceparent");
            probe.consumerTraceId.complete(currentTraceId());
        }

        private String currentTraceId() {
            return tracer.currentSpan() == null ? null : tracer.currentSpan().context().traceId();
        }
    }

    /** Contexto mínimo: web + RabbitMQ + observation/tracing (sem BD, Redis ou Eureka). */
    @SpringBootConfiguration
    @ImportAutoConfiguration({
            PropertyPlaceholderAutoConfiguration.class,
            JacksonAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class,
            SslAutoConfiguration.class,
            ServletWebServerFactoryAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            RestClientAutoConfiguration.class,
            RabbitAutoConfiguration.class,
            ObservationAutoConfiguration.class,
            MicrometerTracingAutoConfiguration.class,
            org.springframework.boot.actuate.autoconfigure.opentelemetry.OpenTelemetryAutoConfiguration.class,
            OpenTelemetryTracingAutoConfiguration.class,
            HttpClientObservationsAutoConfiguration.class,
            WebMvcObservationAutoConfiguration.class
    })
    @Import({GlobalRestClientConfig.class, TraceController.class})
    static class TracingTestApp {
        @Bean
        TraceProbe traceProbe() {
            return new TraceProbe();
        }

        @Bean
        Queue tracingTestQueue() {
            return new AnonymousQueue();
        }
    }
}

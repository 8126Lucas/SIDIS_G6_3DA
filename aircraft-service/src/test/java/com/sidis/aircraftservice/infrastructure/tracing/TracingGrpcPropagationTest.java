package com.sidis.aircraftservice.infrastructure.tracing;

import com.sidis.aircraftservice.infrastructure.grpc.BearerTokenClientInterceptor;
import com.sidis.aircraftservice.infrastructure.grpc.EurekaGrpcChannelManager;
import com.sidis.aircraftservice.infrastructure.grpc.GrpcServerLifecycle;
import com.sidis.aircraftservice.infrastructure.grpc.JwtGrpcServerInterceptor;
import com.sidis.aircraftservice.infrastructure.security.ServiceTokenProvider;
import com.sidis.grpc.aircraft.AircraftGrpcServiceGrpc;
import com.sidis.grpc.aircraft.AircraftResponse;
import com.sidis.grpc.aircraft.GetAircraftByRegistrationRequest;
import io.grpc.stub.StreamObserver;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.MicrometerTracingAutoConfiguration;
import org.springframework.boot.actuate.autoconfigure.tracing.OpenTelemetryTracingAutoConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Ticket #60: o trace atravessa a chamada gRPC interna. Usa o cliente real (EurekaGrpcChannelManager) e o
 * servidor real (GrpcServerLifecycle) com o ObservationRegistry do Spring Boot; o serviço gRPC regista o
 * trace em que corre. Sem TLS (o mTLS do gRPC está coberto pelo MtlsGrpcTest).
 */
@SpringBootTest(classes = TracingGrpcPropagationTest.TracingTestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "management.otlp.tracing.export.enabled=false")
@AutoConfigureObservability(metrics = false)
class TracingGrpcPropagationTest {

    private static final String SERVICE_ID = "aircraft-service";

    @Autowired
    private ObservationRegistry observationRegistry;

    @Autowired
    private Tracer tracer;

    private GrpcServerLifecycle server;
    private EurekaGrpcChannelManager channelManager;

    @AfterEach
    void stop() {
        if (channelManager != null) {
            channelManager.shutdown();
        }
        if (server != null) {
            server.stop();
        }
    }

    @Test
    void grpcServerRunsInTheCallersTrace() throws Exception {
        TracedAircraftService service = new TracedAircraftService(tracer);
        JwtDecoder decoder = token -> Jwt.withTokenValue(token).header("alg", "none")
                .claim("realm_access", Map.of("roles", List.of("SERVICE"))).build();
        int port = freePort();
        server = new GrpcServerLifecycle(port, List.of(service), new JwtGrpcServerInterceptor(decoder),
                new DefaultSslBundleRegistry(), "", observationRegistry);
        server.start();

        ServiceTokenProvider tokens = mock(ServiceTokenProvider.class);
        when(tokens.token()).thenReturn("test-service-token");
        DiscoveryClient discovery = mock(DiscoveryClient.class);
        when(discovery.getInstances(SERVICE_ID)).thenReturn(List.of(new DefaultServiceInstance(
                "aircraft-1", SERVICE_ID, "localhost", 8081, false, Map.of("grpc.port", String.valueOf(port)))));
        channelManager = new EurekaGrpcChannelManager(discovery, new BearerTokenClientInterceptor(tokens),
                new DefaultSslBundleRegistry(), "", observationRegistry);

        // o "pedido" que chega ao serviço chamador (ex.: o handler REST que precisa do avião)
        Span caller = tracer.nextSpan().name("caller").start();
        try (Tracer.SpanInScope ignored = tracer.withSpan(caller)) {
            AircraftResponse response = AircraftGrpcServiceGrpc.newBlockingStub(channelManager.getChannel(SERVICE_ID))
                    .withDeadlineAfter(10, TimeUnit.SECONDS)
                    .getAircraftByRegistration(GetAircraftByRegistrationRequest.newBuilder()
                            .setRegistrationNumber("CS-TRC").build());
            assertEquals("CS-TRC", response.getRegistrationNumber());
        } finally {
            caller.end();
        }

        assertNotNull(service.traceId, "o serviço gRPC não correu dentro de um span");
        assertEquals(caller.context().traceId(), service.traceId);
        // o servidor tem o seu próprio span (filho), não reutiliza o do chamador
        assertNotEquals(caller.context().spanId(), service.spanId);
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** Serviço gRPC mínimo que regista o span em que corre. */
    private static final class TracedAircraftService extends AircraftGrpcServiceGrpc.AircraftGrpcServiceImplBase {
        private final Tracer tracer;
        volatile String traceId;
        volatile String spanId;

        TracedAircraftService(Tracer tracer) {
            this.tracer = tracer;
        }

        @Override
        public void getAircraftByRegistration(GetAircraftByRegistrationRequest request,
                                              StreamObserver<AircraftResponse> observer) {
            Span current = tracer.currentSpan();
            if (current != null) {
                traceId = current.context().traceId();
                spanId = current.context().spanId();
            }
            observer.onNext(AircraftResponse.newBuilder().setRegistrationNumber(request.getRegistrationNumber()).build());
            observer.onCompleted();
        }
    }

    @SpringBootConfiguration
    @ImportAutoConfiguration({
            ObservationAutoConfiguration.class,
            MicrometerTracingAutoConfiguration.class,
            org.springframework.boot.actuate.autoconfigure.opentelemetry.OpenTelemetryAutoConfiguration.class,
            OpenTelemetryTracingAutoConfiguration.class
    })
    static class TracingTestApp {
    }
}

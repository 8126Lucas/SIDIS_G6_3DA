package com.sidis.aircraftservice.infrastructure.mtls;

import io.micrometer.observation.ObservationRegistry;
import com.sidis.aircraftservice.infrastructure.grpc.BearerTokenClientInterceptor;
import com.sidis.aircraftservice.infrastructure.grpc.EurekaGrpcChannelManager;
import com.sidis.aircraftservice.infrastructure.grpc.GrpcServerLifecycle;
import com.sidis.aircraftservice.infrastructure.grpc.JwtGrpcServerInterceptor;
import com.sidis.aircraftservice.infrastructure.security.ServiceTokenProvider;
import com.sidis.grpc.aircraft.AircraftGrpcServiceGrpc;
import com.sidis.grpc.aircraft.AircraftResponse;
import com.sidis.grpc.aircraft.GetAircraftByRegistrationRequest;
import io.grpc.ChannelCredentials;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.TlsChannelCredentials;
import io.grpc.stub.MetadataUtils;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundleKey;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.ssl.SslStoreBundle;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * mTLS no gRPC (ticket #59): o GrpcServerLifecycle real (servidor) e o EurekaGrpcChannelManager real (cliente)
 * com o mesmo SSL bundle "internal" que o perfil "mtls" configura.
 */
class MtlsGrpcTest {

    private static final String BUNDLE = "internal";
    private static final String SERVICE_ID = "aircraft-service";

    private final TestPki groupCa;
    private final TestPki rogueCa;
    private SslBundles sslBundles;
    private GrpcServerLifecycle server;
    private EurekaGrpcChannelManager channelManager;
    private int port;

    MtlsGrpcTest() throws Exception {
        this.groupCa = new TestPki("SIDIS test CA");
        this.rogueCa = new TestPki("Rogue CA");
    }

    @BeforeEach
    void startServer() throws Exception {
        SslBundle bundle = SslBundle.of(
                SslStoreBundle.of(groupCa.keyStore(), TestPki.PASSWORD, groupCa.trustStore()),
                SslBundleKey.of(TestPki.PASSWORD));
        sslBundles = new DefaultSslBundleRegistry(BUNDLE, bundle);

        // Token de serviço válido (papel SERVICE), para que só o TLS decida se a chamada passa
        JwtDecoder decoder = token -> Jwt.withTokenValue(token)
                .header("alg", "none")
                .claim("preferred_username", "maintenance-service")
                .claim("realm_access", Map.of("roles", List.of("SERVICE")))
                .build();

        port = freePort();
        server = new GrpcServerLifecycle(port, List.of(new FixedAircraftService()),
                new JwtGrpcServerInterceptor(decoder), sslBundles, BUNDLE, ObservationRegistry.NOOP);
        server.start();
    }

    @AfterEach
    void stop() {
        if (channelManager != null) {
            channelManager.shutdown();
        }
        server.stop();
    }

    @Test
    void channelManagerWithServiceCertificateReachesTheServer() {
        ServiceTokenProvider tokens = mock(ServiceTokenProvider.class);
        when(tokens.token()).thenReturn("test-service-token");
        DiscoveryClient discovery = mock(DiscoveryClient.class);
        when(discovery.getInstances(SERVICE_ID)).thenReturn(List.of(new DefaultServiceInstance(
                "aircraft-1", SERVICE_ID, "localhost", 8081, true, Map.of("grpc.port", String.valueOf(port)))));

        channelManager = new EurekaGrpcChannelManager(discovery, new BearerTokenClientInterceptor(tokens),
                sslBundles, BUNDLE, ObservationRegistry.NOOP);

        AircraftResponse response = AircraftGrpcServiceGrpc.newBlockingStub(channelManager.getChannel(SERVICE_ID))
                .withDeadlineAfter(10, TimeUnit.SECONDS)
                .getAircraftByRegistration(request());
        assertEquals("CS-MTLS", response.getRegistrationNumber());
    }

    @Test
    void channelManagerRejectsServerFromAnotherCa() throws Exception {
        // O cliente tem um certificado válido da CA do grupo (o servidor aceita-o), mas só confia na outra CA:
        // a falha vem de o cliente recusar o certificado do servidor
        SslBundle clientBundle = SslBundle.of(
                SslStoreBundle.of(groupCa.keyStore(), TestPki.PASSWORD, rogueCa.trustStore()),
                SslBundleKey.of(TestPki.PASSWORD));
        ServiceTokenProvider tokens = mock(ServiceTokenProvider.class);
        when(tokens.token()).thenReturn("test-service-token");
        DiscoveryClient discovery = mock(DiscoveryClient.class);
        when(discovery.getInstances(SERVICE_ID)).thenReturn(List.of(new DefaultServiceInstance(
                "aircraft-1", SERVICE_ID, "localhost", 8081, true, Map.of("grpc.port", String.valueOf(port)))));

        channelManager = new EurekaGrpcChannelManager(discovery, new BearerTokenClientInterceptor(tokens),
                new DefaultSslBundleRegistry(BUNDLE, clientBundle), BUNDLE, ObservationRegistry.NOOP);

        var stub = AircraftGrpcServiceGrpc.newBlockingStub(channelManager.getChannel(SERVICE_ID))
                .withDeadlineAfter(10, TimeUnit.SECONDS);
        StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                () -> stub.getAircraftByRegistration(request()));
        assertEquals(Status.Code.UNAVAILABLE, error.getStatus().getCode(), error.getStatus().toString());
    }

    @Test
    void plaintextClientIsRejected() {
        assertUnavailable(InsecureChannelCredentials.create());
    }

    @Test
    void tlsClientWithoutCertificateIsRejected() throws Exception {
        assertUnavailable(TlsChannelCredentials.newBuilder()
                .trustManager(groupCa.trustManagers().getTrustManagers())
                .build());
    }

    @Test
    void clientWithCertificateFromAnotherCaIsRejected() throws Exception {
        assertUnavailable(TlsChannelCredentials.newBuilder()
                .keyManager(rogueCa.keyManagers().getKeyManagers())
                .trustManager(groupCa.trustManagers().getTrustManagers())
                .build());
    }

    private void assertUnavailable(ChannelCredentials credentials) {
        ManagedChannel channel = Grpc.newChannelBuilderForAddress("localhost", port, credentials).build();
        try {
            Metadata auth = new Metadata();
            auth.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer test-service-token");
            var stub = AircraftGrpcServiceGrpc.newBlockingStub(channel)
                    .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(auth))
                    .withDeadlineAfter(10, TimeUnit.SECONDS);
            StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                    () -> stub.getAircraftByRegistration(request()));
            assertEquals(Status.Code.UNAVAILABLE, error.getStatus().getCode(), error.getStatus().toString());
        } finally {
            channel.shutdownNow();
        }
    }

    private static GetAircraftByRegistrationRequest request() {
        return GetAircraftByRegistrationRequest.newBuilder().setRegistrationNumber("CS-MTLS").build();
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** Serviço gRPC mínimo: responde sempre com a matrícula pedida. */
    private static final class FixedAircraftService extends AircraftGrpcServiceGrpc.AircraftGrpcServiceImplBase {
        @Override
        public void getAircraftByRegistration(GetAircraftByRegistrationRequest request,
                                              StreamObserver<AircraftResponse> observer) {
            observer.onNext(AircraftResponse.newBuilder()
                    .setRegistrationNumber(request.getRegistrationNumber())
                    .setModelName("A320neo")
                    .build());
            observer.onCompleted();
        }
    }
}

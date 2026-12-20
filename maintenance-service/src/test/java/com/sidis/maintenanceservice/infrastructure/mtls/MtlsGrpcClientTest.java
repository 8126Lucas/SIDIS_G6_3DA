package com.sidis.maintenanceservice.infrastructure.mtls;

import io.micrometer.observation.ObservationRegistry;
import com.sidis.grpc.aircraft.AircraftGrpcServiceGrpc;
import com.sidis.grpc.aircraft.AircraftResponse;
import com.sidis.grpc.aircraft.GetAircraftByRegistrationRequest;
import com.sidis.maintenanceservice.infrastructure.grpc.BearerTokenClientInterceptor;
import com.sidis.maintenanceservice.infrastructure.grpc.EurekaGrpcChannelManager;
import com.sidis.maintenanceservice.infrastructure.security.ServiceTokenProvider;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.TlsServerCredentials;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.ssl.DefaultSslBundleRegistry;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundleKey;
import org.springframework.boot.ssl.SslStoreBundle;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;

import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * mTLS no cliente gRPC do maintenance-service (ticket #59): o EurekaGrpcChannelManager real, com o SSL bundle
 * "internal", apresenta o certificado do serviço e só aceita servidores com certificado da CA do grupo.
 * O servidor do teste faz o papel do aircraft-service (TLS com certificado de cliente obrigatório).
 */
class MtlsGrpcClientTest {

    private static final String BUNDLE = "internal";
    private static final String SERVICE_ID = "aircraft-service";

    private final TestPki groupCa;
    private final TestPki rogueCa;
    private EurekaGrpcChannelManager channelManager;
    private Server server;
    private int port;

    MtlsGrpcClientTest() throws Exception {
        this.groupCa = new TestPki("SIDIS test CA");
        this.rogueCa = new TestPki("Rogue CA");
    }

    @BeforeEach
    void channelManager() throws Exception {
        SslBundle bundle = SslBundle.of(
                SslStoreBundle.of(groupCa.keyStore(), TestPki.PASSWORD, groupCa.trustStore()),
                SslBundleKey.of(TestPki.PASSWORD));

        port = freePort();
        ServiceTokenProvider tokens = mock(ServiceTokenProvider.class);
        when(tokens.token()).thenReturn("test-service-token");
        DiscoveryClient discovery = mock(DiscoveryClient.class);
        when(discovery.getInstances(SERVICE_ID)).thenReturn(List.of(new DefaultServiceInstance(
                "aircraft-1", SERVICE_ID, "localhost", 8081, true, Map.of("grpc.port", String.valueOf(port)))));

        channelManager = new EurekaGrpcChannelManager(discovery, new BearerTokenClientInterceptor(tokens),
                new DefaultSslBundleRegistry(BUNDLE, bundle), BUNDLE, ObservationRegistry.NOOP);
    }

    @AfterEach
    void stop() throws Exception {
        channelManager.shutdown();
        if (server != null) {
            server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void presentsServiceCertificateToServerOfTheGroupCa() throws Exception {
        startServer(groupCa);
        AircraftResponse response = call();
        assertEquals("CS-MTLS", response.getRegistrationNumber());
    }

    @Test
    void rejectsServerWithCertificateFromAnotherCa() throws Exception {
        startServer(rogueCa);
        StatusRuntimeException error = assertThrows(StatusRuntimeException.class, this::call);
        assertEquals(Status.Code.UNAVAILABLE, error.getStatus().getCode(), error.getStatus().toString());
    }

    private AircraftResponse call() {
        return AircraftGrpcServiceGrpc.newBlockingStub(channelManager.getChannel(SERVICE_ID))
                .withDeadlineAfter(10, TimeUnit.SECONDS)
                .getAircraftByRegistration(GetAircraftByRegistrationRequest.newBuilder()
                        .setRegistrationNumber("CS-MTLS")
                        .build());
    }

    /** Servidor gRPC com o certificado de {@code identity}, que exige certificado de cliente da CA do grupo. */
    private void startServer(TestPki identity) throws Exception {
        TlsServerCredentials credentials = (TlsServerCredentials) TlsServerCredentials.newBuilder()
                .keyManager(identity.keyManagers().getKeyManagers())
                .trustManager(groupCa.trustManagers().getTrustManagers())
                .clientAuth(TlsServerCredentials.ClientAuth.REQUIRE)
                .build();
        server = NettyServerBuilder.forPort(port, credentials)
                .addService(new FixedAircraftService())
                .build()
                .start();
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
                    .build());
            observer.onCompleted();
        }
    }
}

package com.sidis.routeservice.infrastructure.mtls;

import io.micrometer.observation.ObservationRegistry;
import com.sidis.grpc.route.GetRouteByIdRequest;
import com.sidis.grpc.route.RouteGrpcServiceGrpc;
import com.sidis.grpc.route.RouteResponse;
import com.sidis.routeservice.Route.infrastructure.grpc.GrpcServerLifecycle;
import com.sidis.routeservice.Route.infrastructure.grpc.JwtGrpcServerInterceptor;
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
import org.springframework.boot.ssl.SslStoreBundle;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * mTLS no servidor gRPC do route-service (ticket #59): o GrpcServerLifecycle real com o SSL bundle
 * "internal" exige um certificado de cliente emitido pela CA do grupo.
 */
class MtlsGrpcServerTest {

    private static final String BUNDLE = "internal";

    private final TestPki groupCa;
    private final TestPki rogueCa;
    private GrpcServerLifecycle server;
    private int port;

    MtlsGrpcServerTest() throws Exception {
        this.groupCa = new TestPki("SIDIS test CA");
        this.rogueCa = new TestPki("Rogue CA");
    }

    @BeforeEach
    void startServer() throws Exception {
        SslBundle bundle = SslBundle.of(
                SslStoreBundle.of(groupCa.keyStore(), TestPki.PASSWORD, groupCa.trustStore()),
                SslBundleKey.of(TestPki.PASSWORD));

        // Token de serviço válido (papel SERVICE), para que só o TLS decida se a chamada passa
        JwtDecoder decoder = token -> Jwt.withTokenValue(token)
                .header("alg", "none")
                .claim("preferred_username", "aircraft-service")
                .claim("realm_access", Map.of("roles", List.of("SERVICE")))
                .build();

        port = freePort();
        server = new GrpcServerLifecycle(port, List.of(new FixedRouteService()),
                new JwtGrpcServerInterceptor(decoder), new DefaultSslBundleRegistry(BUNDLE, bundle), BUNDLE, ObservationRegistry.NOOP);
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop();
    }

    @Test
    void clientWithGroupCertificateIsAccepted() throws Exception {
        ManagedChannel channel = channel(TlsChannelCredentials.newBuilder()
                .keyManager(groupCa.keyManagers().getKeyManagers())
                .trustManager(groupCa.trustManagers().getTrustManagers())
                .build());
        try {
            assertEquals(42L, stub(channel).getRouteById(request()).getRouteId());
        } finally {
            channel.shutdownNow();
        }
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
        ManagedChannel channel = channel(credentials);
        try {
            StatusRuntimeException error = assertThrows(StatusRuntimeException.class,
                    () -> stub(channel).getRouteById(request()));
            assertEquals(Status.Code.UNAVAILABLE, error.getStatus().getCode(), error.getStatus().toString());
        } finally {
            channel.shutdownNow();
        }
    }

    private ManagedChannel channel(ChannelCredentials credentials) {
        return Grpc.newChannelBuilderForAddress("localhost", port, credentials).build();
    }

    private static RouteGrpcServiceGrpc.RouteGrpcServiceBlockingStub stub(ManagedChannel channel) {
        Metadata auth = new Metadata();
        auth.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer test-service-token");
        return RouteGrpcServiceGrpc.newBlockingStub(channel)
                .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(auth))
                .withDeadlineAfter(10, TimeUnit.SECONDS);
    }

    private static GetRouteByIdRequest request() {
        return GetRouteByIdRequest.newBuilder().setRouteId(42L).build();
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    /** Serviço gRPC mínimo: devolve sempre a rota pedida. */
    private static final class FixedRouteService extends RouteGrpcServiceGrpc.RouteGrpcServiceImplBase {
        @Override
        public void getRouteById(GetRouteByIdRequest request, StreamObserver<RouteResponse> observer) {
            observer.onNext(RouteResponse.newBuilder()
                    .setRouteId(request.getRouteId())
                    .setRouteName("OPO-LIS")
                    .build());
            observer.onCompleted();
        }
    }
}

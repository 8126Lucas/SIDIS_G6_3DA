package com.sidis.routeservice.Route.infrastructure.grpc;

import io.grpc.BindableService;
import io.grpc.Server;
import io.grpc.ServerCredentials;
import io.grpc.TlsServerCredentials;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.micrometer.core.instrument.binder.grpc.ObservationGrpcServerInterceptor;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;


@Component
public class GrpcServerLifecycle implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(GrpcServerLifecycle.class);
    private final int port;
    private final List<BindableService> grpcServices;
    private final JwtGrpcServerInterceptor jwtInterceptor;
    private final SslBundle tlsBundle;
    private final ObservationGrpcServerInterceptor observationInterceptor;
    private final GrpcAccessLogInterceptor accessLogInterceptor = new GrpcAccessLogInterceptor();
    private Server server;
    private volatile boolean running = false;

    public GrpcServerLifecycle(
            @Value("${grpc.server.port}") int port,
            List<BindableService> grpcServices,
            JwtGrpcServerInterceptor jwtInterceptor,
            SslBundles sslBundles,
            @Value("${aisafe.mtls.bundle:}") String mtlsBundle,
            ObservationRegistry observationRegistry) {
        this.port = port;
        // Tracing (#60): lê o traceparent dos metadados e abre o span de servidor da chamada
        this.observationInterceptor = new ObservationGrpcServerInterceptor(observationRegistry);
        this.grpcServices = grpcServices;
        this.jwtInterceptor = jwtInterceptor;
        // Perfil "mtls": TLS com certificado de cliente obrigatório (CA privada); sem ele, texto simples
        this.tlsBundle = StringUtils.hasText(mtlsBundle) ? sslBundles.getBundle(mtlsBundle) : null;
    }

    private ServerCredentials mtlsCredentials() {
        return TlsServerCredentials.newBuilder()
                .keyManager(tlsBundle.getManagers().getKeyManagers())
                .trustManager(tlsBundle.getManagers().getTrustManagers())
                .clientAuth(TlsServerCredentials.ClientAuth.REQUIRE)
                .build();
    }

    @Override
    public void start() {
        try {
            NettyServerBuilder builder = tlsBundle != null
                    ? NettyServerBuilder.forPort(port, mtlsCredentials())
                    : NettyServerBuilder.forPort(port);
            for (BindableService service : grpcServices) {
                // o último interceptor corre primeiro: o span cobre a linha de acesso e a validação do JWT
                builder.addService(ServerInterceptors.intercept(service, jwtInterceptor, accessLogInterceptor,
                        observationInterceptor));
            }
            server = builder.build().start();
            running = true;
            log.info("gRPC server started on port {} ({})", server.getPort(), tlsBundle != null ? "mTLS" : "plaintext");
        } catch (IOException e) {
            throw new IllegalStateException("Failed to start gRPC server on port " + port, e);
        }
    }

    @Override
    public void stop() {
        if (server != null) {
            server.shutdown();
            try {
                if (!server.awaitTermination(5, TimeUnit.SECONDS)) {
                    server.shutdownNow();
                }
            } catch (InterruptedException e) {
                server.shutdownNow();
                Thread.currentThread().interrupt();
            }
            running = false;
            log.info("gRPC server stopped");
        }
    }

    @Override
    public boolean isRunning() {
        return running;
    }
}
package com.sidis.routeservice.Route.infrastructure.grpc;

import io.grpc.BindableService;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;


@Component
public class GrpcServerLifecycle implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(GrpcServerLifecycle.class);
    private final int port;
    private final List<BindableService> grpcServices;
    private final JwtGrpcServerInterceptor jwtInterceptor;
    private Server server;
    private volatile boolean running = false;

    public GrpcServerLifecycle(
            @Value("${grpc.server.port}") int port,
            List<BindableService> grpcServices,
            JwtGrpcServerInterceptor jwtInterceptor) {
        this.port = port;
        this.grpcServices = grpcServices;
        this.jwtInterceptor = jwtInterceptor;
    }

    @Override
    public void start() {
        try {
            NettyServerBuilder builder = NettyServerBuilder.forPort(port);
            for (BindableService service : grpcServices) {
                builder.addService(ServerInterceptors.intercept(service, jwtInterceptor));
            }
            server = builder.build().start();
            running = true;
            log.info("gRPC server started on port {}", server.getPort());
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
package com.sidis.maintenanceservice.infrastructure.grpc;

import io.grpc.Channel;
import io.grpc.ChannelCredentials;
import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.TlsChannelCredentials;
import io.micrometer.core.instrument.binder.grpc.ObservationGrpcClientInterceptor;
import io.micrometer.observation.ObservationRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

@Component
public class EurekaGrpcChannelManager {
    private final DiscoveryClient discoveryClient;
    private final BearerTokenClientInterceptor bearerTokenInterceptor;
    private final Map<String, ManagedChannel> channels = new ConcurrentHashMap<>();
    private final AtomicInteger roundRobinCounter = new AtomicInteger(0);
    private final ChannelCredentials credentials;
    private final ObservationGrpcClientInterceptor observationInterceptor;

    public EurekaGrpcChannelManager(DiscoveryClient discoveryClient,
                                    BearerTokenClientInterceptor bearerTokenInterceptor,
                                    SslBundles sslBundles,
                                    @Value("${aisafe.mtls.bundle:}") String mtlsBundle,
                                    ObservationRegistry observationRegistry) {
        this.discoveryClient = discoveryClient;
        this.bearerTokenInterceptor = bearerTokenInterceptor;
        // Tracing (#60): span de cliente por chamada e traceparent nos metadados gRPC
        this.observationInterceptor = new ObservationGrpcClientInterceptor(observationRegistry);
        // Perfil "mtls": o cliente apresenta o certificado do serviço e só confia na CA privada
        this.credentials = StringUtils.hasText(mtlsBundle)
                ? mtlsCredentials(sslBundles.getBundle(mtlsBundle))
                : InsecureChannelCredentials.create();
    }

    private static ChannelCredentials mtlsCredentials(SslBundle bundle) {
        return TlsChannelCredentials.newBuilder()
                .keyManager(bundle.getManagers().getKeyManagers())
                .trustManager(bundle.getManagers().getTrustManagers())
                .build();
    }

    public Channel getChannel(String serviceId) {
        List<ServiceInstance> instances = discoveryClient.getInstances(serviceId);
        if (instances == null || instances.isEmpty()) {
            throw Status.UNAVAILABLE.withDescription("No instances available in Eureka for service: " + serviceId)
                    .asRuntimeException();
        }

        int index = Math.floorMod(roundRobinCounter.getAndIncrement(), instances.size());
        ServiceInstance instance = instances.get(index);

        String grpcPortStr = instance.getMetadata().get("grpc.port");
        if (grpcPortStr == null || grpcPortStr.isBlank()) {
            throw new IllegalStateException("Missing 'grpc.port' metadata in Eureka for service: " + serviceId);
        }

        int grpcPort = Integer.parseInt(grpcPortStr.trim());
        String targetKey = instance.getHost() + ":" + grpcPort;

        return channels.compute(targetKey, (key, existing) -> {
            if (existing != null && !existing.isShutdown() && !existing.isTerminated()) {
                return existing;
            }
            return Grpc.newChannelBuilderForAddress(instance.getHost(), grpcPort, credentials)
                    .disableRetry()
                    .intercept(bearerTokenInterceptor, observationInterceptor)
                    .build();
        });
    }

    @PreDestroy
    public void shutdown() {
        for (ManagedChannel channel : channels.values()) {
            channel.shutdown();
            try {
                if (!channel.awaitTermination(5, TimeUnit.SECONDS)) {
                    channel.shutdownNow();
                }
            } catch (InterruptedException e) {
                channel.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        channels.clear();
    }
}
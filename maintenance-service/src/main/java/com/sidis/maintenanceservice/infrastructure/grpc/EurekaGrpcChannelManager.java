package com.sidis.maintenanceservice.infrastructure.grpc;

import io.grpc.Channel;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import jakarta.annotation.PreDestroy;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.stereotype.Component;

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

    public EurekaGrpcChannelManager(DiscoveryClient discoveryClient, BearerTokenClientInterceptor bearerTokenInterceptor) {
        this.discoveryClient = discoveryClient;
        this.bearerTokenInterceptor = bearerTokenInterceptor;
    }

    public Channel getChannel(String serviceId) {
        List<ServiceInstance> instances = discoveryClient.getInstances(serviceId);
        if (instances == null || instances.isEmpty()) {
            throw new IllegalStateException("No instances available in Eureka for service: " + serviceId);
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
            return ManagedChannelBuilder
                    .forAddress(instance.getHost(), grpcPort)
                    .usePlaintext()
                    .intercept(bearerTokenInterceptor)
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
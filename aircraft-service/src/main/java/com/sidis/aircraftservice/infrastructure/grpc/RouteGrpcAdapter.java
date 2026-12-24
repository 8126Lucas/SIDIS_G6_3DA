package com.sidis.aircraftservice.infrastructure.grpc;

import com.sidis.aircraftservice.infrastructure.client.RouteClient;
import com.sidis.aircraftservice.infrastructure.client.RouteClientDTO;
import com.sidis.aircraftservice.infrastructure.client.RouteRestClientService;
import com.sidis.grpc.route.GetAllRoutesRequest;
import com.sidis.grpc.route.GetAllRoutesResponse;
import com.sidis.grpc.route.GetRouteByIdRequest;
import com.sidis.grpc.route.RouteGrpcServiceGrpc;
import com.sidis.grpc.route.RouteResponse;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.TimeUnit;

@Component
@Primary
public class RouteGrpcAdapter implements RouteClient {
    private static final String TARGET_SERVICE = "route-service";
    private final EurekaGrpcChannelManager channelManager;
    private final RouteRestClientService restFallback;
    private final Duration timeout;

    public RouteGrpcAdapter(EurekaGrpcChannelManager channelManager, RouteRestClientService restFallback,
                            @Value("${aisafe.resilience.timeout}") Duration timeout) {
        this.channelManager = channelManager;
        this.restFallback = restFallback;
        this.timeout = timeout;
    }

    private RouteGrpcServiceGrpc.RouteGrpcServiceBlockingStub blockingStub() {
        return RouteGrpcServiceGrpc.newBlockingStub(channelManager.getChannel(TARGET_SERVICE))
                .withDeadlineAfter(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }

    @Override
    @Bulkhead(name = "routeGrpc")
    @CircuitBreaker(name = "routeGrpc")
    @Retry(name = "routeGrpc")
    public List<RouteClientDTO> getAllRoutes() {
        GetAllRoutesResponse response = blockingStub()
                .getAllRoutes(GetAllRoutesRequest.getDefaultInstance());
        return response.getRoutesList().stream()
                .map(this::toDto)
                .toList();
    }

    @Override
    @Bulkhead(name = "routeGrpc")
    @CircuitBreaker(name = "routeGrpc")
    @Retry(name = "routeGrpc")
    public RouteClientDTO getRouteById(Long routeId) {
        try {
            RouteResponse response = blockingStub()
                    .getRouteById(GetRouteByIdRequest.newBuilder()
                            .setRouteId(routeId)
                            .build());
            return toDto(response);
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == Status.Code.NOT_FOUND) {
                throw new NoSuchElementException("Route not found: " + routeId, e);
            }
            throw e;
        }
    }

    @Override
    public List<RouteClientDTO> getRoutesByAircraft(String registration) {
        return restFallback.getRoutesByAircraft(registration);
    }

    private RouteClientDTO toDto(RouteResponse proto) {
        Integer requiredCapacity = proto.hasRequiredCapacity() ? proto.getRequiredCapacity() : null;
        return new RouteClientDTO(
                proto.getRouteId(),
                proto.getRouteName(),
                proto.getOriginAirportIata(),
                proto.getDestinationAirportIata(),
                proto.getDistanceKm(),
                new RouteClientDTO.RouteRequirementsDTO(requiredCapacity)
        );
    }
}

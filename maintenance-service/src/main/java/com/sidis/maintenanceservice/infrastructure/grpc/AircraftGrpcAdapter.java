package com.sidis.maintenanceservice.infrastructure.grpc;

import com.sidis.grpc.aircraft.AircraftGrpcServiceGrpc;
import com.sidis.grpc.aircraft.AircraftResponse;
import com.sidis.grpc.aircraft.GetAircraftByRegistrationRequest;
import com.sidis.maintenanceservice.infrastructure.client.AircraftClient;
import com.sidis.maintenanceservice.infrastructure.client.AircraftClientDTO;
import com.sidis.maintenanceservice.infrastructure.client.AircraftRestClientService;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Component
@Primary
public class AircraftGrpcAdapter implements AircraftClient {
    private static final String TARGET_SERVICE = "aircraft-service";
    private static final long DEADLINE_SECONDS = 3L;
    private final EurekaGrpcChannelManager channelManager;
    private final AircraftRestClientService restFallback;

    public AircraftGrpcAdapter(EurekaGrpcChannelManager channelManager, AircraftRestClientService restFallback) {
        this.channelManager = channelManager;
        this.restFallback = restFallback;
    }

    private AircraftGrpcServiceGrpc.AircraftGrpcServiceBlockingStub blockingStub() {
        return AircraftGrpcServiceGrpc.newBlockingStub(channelManager.getChannel(TARGET_SERVICE))
                .withDeadlineAfter(DEADLINE_SECONDS, TimeUnit.SECONDS);
    }

    @Override
    public List<AircraftClientDTO> findAll() {
        return restFallback.findAll();
    }

    @Override
    @CircuitBreaker(name = "aircraftGrpc")
    @Retry(name = "aircraftGrpc")
    public Optional<AircraftClientDTO> findAircraftByRegistration(String registrationNumber) {
        try {
            AircraftResponse response = blockingStub()
                    .getAircraftByRegistration(GetAircraftByRegistrationRequest.newBuilder()
                            .setRegistrationNumber(registrationNumber)
                            .build());
            return Optional.of(toDto(response));
        } catch (StatusRuntimeException e) {
            if (e.getStatus().getCode() == Status.Code.NOT_FOUND) {
                return Optional.empty();
            }
            throw e;
        }
    }

    @Override
    @CircuitBreaker(name = "aircraftGrpc")
    @Retry(name = "aircraftGrpc")
    public String findAircraftModelNameByRegistrationNumber(String registrationNumber) {
        return findAircraftByRegistration(registrationNumber)
                .map(AircraftClientDTO::modelName)
                .orElse("");
    }

    private AircraftClientDTO toDto(AircraftResponse proto) {
        return new AircraftClientDTO(
                proto.getRegistrationNumber(),
                proto.getModelName(),
                proto.getTotalFlightHours()
        );
    }
}
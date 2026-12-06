package com.sidis.aircraftservice.infrastructure.grpc;

import com.sidis.aircraftservice.Aircraft.application.AircraftSearchService;
import com.sidis.grpc.aircraft.AircraftGrpcServiceGrpc;
import com.sidis.grpc.aircraft.AircraftResponse;
import com.sidis.grpc.aircraft.GetAircraftByRegistrationRequest;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.springframework.stereotype.Service;

@Service
public class AircraftGrpcServiceImpl extends AircraftGrpcServiceGrpc.AircraftGrpcServiceImplBase {
    private final AircraftSearchService aircraftSearchService;
    private final AircraftGrpcOutboundAdapter outboundAdapter;

    public AircraftGrpcServiceImpl(AircraftSearchService aircraftSearchService, AircraftGrpcOutboundAdapter outboundAdapter) {
        this.aircraftSearchService = aircraftSearchService;
        this.outboundAdapter = outboundAdapter;
    }

    @Override
    public void getAircraftByRegistration(GetAircraftByRegistrationRequest request, StreamObserver<AircraftResponse> responseObserver) {
        String registration = request.getRegistrationNumber();
        if (registration.isBlank()) {
            responseObserver.onError(
                    Status.INVALID_ARGUMENT
                    .withDescription("Registration number must not be blank")
                    .asRuntimeException()
            );
            return;
        }

        try {
            aircraftSearchService
                    .spotAircraftInHangar(registration)
                    .map(outboundAdapter::toProto)
                    .ifPresentOrElse(
                            response -> {
                                responseObserver.onNext(response);
                                responseObserver.onCompleted();
                            },
                            () -> responseObserver.onError(Status.NOT_FOUND
                                    .withDescription("Aircraft not found: " + registration)
                                    .asRuntimeException())
                    );
        } catch (IllegalArgumentException e) {
            responseObserver.onError(
                    Status.INVALID_ARGUMENT
                    .withDescription(e.getMessage())
                    .asRuntimeException()
            );
        } catch (Exception e) {
            responseObserver.onError(
                    Status.INTERNAL
                    .withDescription("Internal error retrieving aircraft")
                    .asRuntimeException()
            );
        }
    }
}
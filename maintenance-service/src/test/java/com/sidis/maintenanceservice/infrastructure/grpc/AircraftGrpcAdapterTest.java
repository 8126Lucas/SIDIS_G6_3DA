package com.sidis.maintenanceservice.infrastructure.grpc;

import com.sidis.grpc.aircraft.AircraftGrpcServiceGrpc;
import com.sidis.grpc.aircraft.AircraftResponse;
import com.sidis.grpc.aircraft.GetAircraftByRegistrationRequest;
import com.sidis.maintenanceservice.infrastructure.client.AircraftClientDTO;
import com.sidis.maintenanceservice.infrastructure.client.AircraftRestClientService;
import com.sidis.maintenanceservice.infrastructure.security.ServiceTokenProvider;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AircraftGrpcAdapterTest {
    @Mock
    private EurekaGrpcChannelManager channelManager;
    @Mock
    private AircraftRestClientService restFallback;
    @Mock
    private ServiceTokenProvider serviceTokenProvider;
    private Server server;
    private ManagedChannel channel;
    private AircraftGrpcAdapter adapter;
    private final AtomicReference<String> capturedAuthHeader = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        String serverName = InProcessServerBuilder.generateName();

        ServerInterceptor headerCapture = new ServerInterceptor() {
            @Override
            public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
                capturedAuthHeader.set(headers.get(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)));
                return next.startCall(call, headers);
            }
        };

        AircraftGrpcServiceGrpc.AircraftGrpcServiceImplBase fakeServer =
                new AircraftGrpcServiceGrpc.AircraftGrpcServiceImplBase() {
                    @Override
                    public void getAircraftByRegistration(
                            GetAircraftByRegistrationRequest req, StreamObserver<AircraftResponse> obs) {
                        if ("CS-SLOW".equals(req.getRegistrationNumber())) {
                            return; // Leave the RPC pending until the client deadline expires.
                        }
                        if ("CS-MISSING".equals(req.getRegistrationNumber())) {
                            obs.onError(Status.NOT_FOUND.withDescription("Missing").asRuntimeException());
                            return;
                        }
                        obs.onNext(AircraftResponse.newBuilder()
                                .setRegistrationNumber(req.getRegistrationNumber())
                                .setModelName("Boeing 737-800")
                                .setTotalFlightHours(980.5)
                                .build());
                        obs.onCompleted();
                    }
                };

        server = InProcessServerBuilder
                        .forName(serverName)
                        .directExecutor()
                        .addService(ServerInterceptors.intercept(fakeServer, headerCapture))
                        .build()
                        .start();

        when(serviceTokenProvider.token()).thenReturn("maintenance-jwt-token");
        channel = InProcessChannelBuilder
                        .forName(serverName)
                        .directExecutor()
                        .intercept(new BearerTokenClientInterceptor(serviceTokenProvider))
                        .build();
        when(channelManager.getChannel("aircraft-service")).thenReturn(channel);
        adapter = new AircraftGrpcAdapter(channelManager, restFallback, Duration.ofMillis(900));
    }

    @AfterEach
    void tearDown() {
        if (channel != null) channel.shutdownNow();
        if (server != null) server.shutdownNow();
    }

    @Test
    void returnsAircraftDtoAndInjectsBearerToken() {
        Optional<AircraftClientDTO> result = adapter.findAircraftByRegistration("CS-TQB");
        assertEquals("Bearer maintenance-jwt-token", capturedAuthHeader.get());
        assertTrue(result.isPresent());
        assertEquals("CS-TQB", result.get().aircraftRegistration());
        assertEquals("Boeing 737-800", result.get().modelName());
        assertEquals(980.5, result.get().totalFlightHours());
    }

    @Test
    void returnsEmptyOptionalAndBlankModelNameWhenNotFound() {
        assertTrue(adapter.findAircraftByRegistration("CS-MISSING").isEmpty());
        assertEquals("", adapter.findAircraftModelNameByRegistrationNumber("CS-MISSING"));
    }

    @Test
    void slowAircraftLookupExpiresInsteadOfReportingMissingAircraft() {
        var client = new AircraftGrpcAdapter(channelManager, restFallback, Duration.ofMillis(100));
        var failure = assertTimeoutPreemptively(Duration.ofSeconds(2),
                () -> assertThrows(StatusRuntimeException.class, () -> client.findAircraftByRegistration("CS-SLOW")));
        assertEquals(Status.Code.DEADLINE_EXCEEDED, failure.getStatus().getCode());
        verifyNoInteractions(restFallback);
    }
}

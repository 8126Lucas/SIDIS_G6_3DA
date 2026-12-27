package com.sidis.aircraftservice.infrastructure.grpc;

import com.sidis.aircraftservice.infrastructure.client.RouteClientDTO;
import com.sidis.aircraftservice.infrastructure.client.RouteRestClientService;
import com.sidis.aircraftservice.infrastructure.security.ServiceTokenProvider;
import com.sidis.grpc.route.GetAllRoutesRequest;
import com.sidis.grpc.route.GetAllRoutesResponse;
import com.sidis.grpc.route.GetRouteByIdRequest;
import com.sidis.grpc.route.RouteGrpcServiceGrpc;
import com.sidis.grpc.route.RouteResponse;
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
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RouteGrpcAdapterTest {
    @Mock
    private EurekaGrpcChannelManager channelManager;
    @Mock
    private RouteRestClientService restFallback;
    @Mock
    private ServiceTokenProvider serviceTokenProvider;
    private Server server;
    private ManagedChannel channel;
    private RouteGrpcAdapter adapter;
    private final AtomicReference<String> capturedAuthHeader = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        String serverName = InProcessServerBuilder.generateName();

        ServerInterceptor headerCaptureInterceptor = new ServerInterceptor() {
            @Override
            public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(
                    ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
                capturedAuthHeader.set(headers.get(
                        Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)
                ));
                return next.startCall(call, headers);
            }
        };

        RouteGrpcServiceGrpc.RouteGrpcServiceImplBase fakeServer =
                new RouteGrpcServiceGrpc.RouteGrpcServiceImplBase() {
                    @Override
                    public void getAllRoutes(GetAllRoutesRequest req, StreamObserver<GetAllRoutesResponse> obs) {
                        obs.onNext(GetAllRoutesResponse.newBuilder()
                                .addRoutes(RouteResponse.newBuilder()
                                        .setRouteId(1L)
                                        .setRouteName("OPO-LIS")
                                        .setOriginAirportIata("OPO")
                                        .setDestinationAirportIata("LIS")
                                        .setDistanceKm(280.0)
                                        .setRequiredCapacity(150)
                                        .build())
                                .addRoutes(RouteResponse.newBuilder()
                                        .setRouteId(2L)
                                        .setRouteName("LIS-FAO")
                                        .setOriginAirportIata("LIS")
                                        .setDestinationAirportIata("FAO")
                                        .setDistanceKm(215.0)
                                        .build())
                                .build());
                        obs.onCompleted();
                    }

                    @Override
                    public void getRouteById(GetRouteByIdRequest req, StreamObserver<RouteResponse> obs) {
                        if (req.getRouteId() == 998L) {
                            return; // Leave the RPC pending until the client deadline expires.
                        }
                        if (req.getRouteId() == 999L) {
                            obs.onError(Status.NOT_FOUND.withDescription("Not found").asRuntimeException());
                            return;
                        }
                        obs.onNext(RouteResponse.newBuilder()
                                .setRouteId(req.getRouteId())
                                .setRouteName("OPO-MAD")
                                .setOriginAirportIata("OPO")
                                .setDestinationAirportIata("MAD")
                                .setDistanceKm(420.0)
                                .setRequiredCapacity(180)
                                .build());
                        obs.onCompleted();
                    }
                };

        server = InProcessServerBuilder
                            .forName(serverName)
                            .directExecutor()
                            .addService(ServerInterceptors.intercept(fakeServer, headerCaptureInterceptor))
                            .build()
                            .start();

        when(serviceTokenProvider.token()).thenReturn("aircraft-jwt-token");
        channel = InProcessChannelBuilder
                            .forName(serverName)
                            .directExecutor()
                            .intercept(new BearerTokenClientInterceptor(serviceTokenProvider))
                            .build();
        when(channelManager.getChannel("route-service")).thenReturn(channel);
        adapter = new RouteGrpcAdapter(channelManager, restFallback, Duration.ofMillis(900));
    }

    @AfterEach
    void tearDown() {
        if (channel != null) channel.shutdownNow();
        if (server != null) server.shutdownNow();
    }

    @Test
    void mapsAllRoutesIncludingOptionalCapacityAndSendsBearerToken() {
        List<RouteClientDTO> routes = adapter.getAllRoutes();
        assertEquals("Bearer aircraft-jwt-token", capturedAuthHeader.get());
        assertEquals(2, routes.size());
        assertEquals(150, routes.get(0).capacity());
        assertNull(routes.get(1).capacity());
    }

    @Test
    void translatesGrpcNotFoundToNoSuchElementException() {
        assertThrows(NoSuchElementException.class, () -> adapter.getRouteById(999L));
    }

    @Test
    void slowRouteLookupExpiresWithoutCallingRest() {
        var client = new RouteGrpcAdapter(channelManager, restFallback, Duration.ofMillis(100));
        var failure = assertTimeoutPreemptively(Duration.ofSeconds(2),
                () -> assertThrows(StatusRuntimeException.class, () -> client.getRouteById(998L)));
        assertEquals(Status.Code.DEADLINE_EXCEEDED, failure.getStatus().getCode());
        verifyNoInteractions(restFallback);
    }
}

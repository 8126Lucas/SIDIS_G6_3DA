package com.sidis.routeservice.infrastructure.grpc;

import com.sidis.grpc.route.GetAllRoutesRequest;
import com.sidis.grpc.route.GetAllRoutesResponse;
import com.sidis.grpc.route.GetRouteByIdRequest;
import com.sidis.grpc.route.RouteGrpcServiceGrpc;
import com.sidis.grpc.route.RouteResponse;
import com.sidis.routeservice.Route.application.RouteQueryService;
import com.sidis.routeservice.Route.domain.RouteReadModel;
import com.sidis.routeservice.Route.domain.RouteStatus;
import com.sidis.routeservice.Route.infrastructure.grpc.JwtGrpcServerInterceptor;
import com.sidis.routeservice.Route.infrastructure.grpc.RouteGrpcOutboundAdapter;
import com.sidis.routeservice.Route.infrastructure.grpc.RouteGrpcServiceImpl;
import io.grpc.Channel;
import io.grpc.ClientInterceptors;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.MetadataUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RouteGrpcServerContractTest {
    @Mock
    private JwtDecoder jwtDecoder;
    @Mock
    private RouteQueryService routeQueryService;
    private Server server;
    private ManagedChannel channel;

    @BeforeEach
    void setUp() throws Exception {
        String serverName = InProcessServerBuilder.generateName();
        JwtGrpcServerInterceptor interceptor = new JwtGrpcServerInterceptor(jwtDecoder);
        RouteGrpcServiceImpl service = new RouteGrpcServiceImpl(routeQueryService, new RouteGrpcOutboundAdapter());

        server = InProcessServerBuilder
                        .forName(serverName)
                        .directExecutor()
                        .addService(ServerInterceptors.intercept(service, interceptor))
                        .build()
                        .start();
        channel = InProcessChannelBuilder
                        .forName(serverName)
                        .directExecutor()
                        .build();
    }

    @AfterEach
    void tearDown() {
        if (channel != null) channel.shutdownNow();
        if (server != null) server.shutdownNow();
    }

    private RouteGrpcServiceGrpc.RouteGrpcServiceBlockingStub stubWithToken(String token) {
        Channel intercepted = channel;
        if (token != null) {
            Metadata headers = new Metadata();
            headers.put(JwtGrpcServerInterceptor.AUTHORIZATION_KEY, "Bearer " + token);
            intercepted = ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(headers));
        }
        return RouteGrpcServiceGrpc.newBlockingStub(intercepted);
    }

    private void authorizeServiceToken() {
        Jwt jwt = Jwt
                    .withTokenValue("service-token")
                    .header("alg", "RS256")
                    .claim("preferred_username", "service-account-aircraft")
                    .claim("realm_access", Map.of("roles", List.of("SERVICE")))
                    .build();
        when(jwtDecoder.decode("service-token")).thenReturn(jwt);
    }

    @Test
    void rejectsUnauthenticatedCall() {
        StatusRuntimeException ex = assertThrows(StatusRuntimeException.class, () ->
                stubWithToken(null).getAllRoutes(GetAllRoutesRequest.getDefaultInstance()
                )
        );
        assertEquals(Status.Code.UNAUTHENTICATED, ex.getStatus().getCode());
    }

    @Test
    void returnsMappedRoutesWhenAuthorized() {
        authorizeServiceToken();
        RouteReadModel route = new RouteReadModel(
                10L, "OPO-LIS", RouteStatus.ACTIVE, null,
                new RouteReadModel.AirportData("OPO", null),
                new RouteReadModel.AirportData("LIS", null),
                null, 1.0, 280.0,
                new RouteReadModel.RequirementsData(300.0, 160),
                1L);
        when(routeQueryService.findAll()).thenReturn(List.of(route));

        GetAllRoutesResponse response = stubWithToken("service-token").getAllRoutes(GetAllRoutesRequest.getDefaultInstance());

        assertEquals(1, response.getRoutesCount());
        RouteResponse proto = response.getRoutes(0);
        assertEquals(10L, proto.getRouteId());
        assertEquals("OPO", proto.getOriginAirportIata());
        assertEquals("LIS", proto.getDestinationAirportIata());
        assertTrue(proto.hasRequiredCapacity());
        assertEquals(160, proto.getRequiredCapacity());
    }

    @Test
    void returnsNotFoundAndInvalidArgumentProperly() {
        authorizeServiceToken();
        when(routeQueryService.getRouteById(404L)).thenReturn(Optional.empty());

        StatusRuntimeException notFound = assertThrows(StatusRuntimeException.class, () ->
                stubWithToken("service-token").getRouteById(
                        GetRouteByIdRequest.newBuilder().setRouteId(404L).build()
                )
        );
        assertEquals(Status.Code.NOT_FOUND, notFound.getStatus().getCode());

        StatusRuntimeException invalid = assertThrows(StatusRuntimeException.class, () ->
                stubWithToken("service-token").getRouteById(
                        GetRouteByIdRequest.newBuilder().setRouteId(-1L).build()
                )
        );
        assertEquals(Status.Code.INVALID_ARGUMENT, invalid.getStatus().getCode());
    }
}
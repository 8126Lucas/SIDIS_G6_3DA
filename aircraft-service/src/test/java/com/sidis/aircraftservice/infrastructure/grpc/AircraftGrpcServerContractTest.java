package com.sidis.aircraftservice.infrastructure.grpc;

import com.sidis.aircraftservice.Aircraft.application.AircraftSearchService;
import com.sidis.aircraftservice.Aircraft.domain.AircraftAvailability;
import com.sidis.aircraftservice.Aircraft.domain.AircraftRedis;
import com.sidis.grpc.aircraft.AircraftGrpcServiceGrpc;
import com.sidis.grpc.aircraft.AircraftResponse;
import com.sidis.grpc.aircraft.GetAircraftByRegistrationRequest;
import io.grpc.ClientInterceptors;
import io.grpc.Channel;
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

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AircraftGrpcServerContractTest {
    @Mock
    private JwtDecoder jwtDecoder;
    @Mock
    private AircraftSearchService aircraftSearchService;
    private Server server;
    private ManagedChannel channel;

    @BeforeEach
    void setUp() throws Exception {
        String serverName = InProcessServerBuilder.generateName();
        JwtGrpcServerInterceptor interceptor = new JwtGrpcServerInterceptor(jwtDecoder);
        AircraftGrpcServiceImpl service = new AircraftGrpcServiceImpl(aircraftSearchService, new AircraftGrpcOutboundAdapter());

        server = InProcessServerBuilder.forName(serverName)
                .directExecutor()
                .addService(ServerInterceptors.intercept(service, interceptor))
                .build()
                .start();
        channel = InProcessChannelBuilder.forName(serverName)
                .directExecutor()
                .build();
    }

    @AfterEach
    void tearDown() {
        if (channel != null) channel.shutdownNow();
        if (server != null) server.shutdownNow();
    }

    private AircraftGrpcServiceGrpc.AircraftGrpcServiceBlockingStub stubWithToken(String token) {
        Channel intercepted = channel;
        if (token != null) {
            Metadata headers = new Metadata();
            headers.put(JwtGrpcServerInterceptor.AUTHORIZATION_KEY, "Bearer " + token);
            intercepted = ClientInterceptors.intercept(channel, MetadataUtils.newAttachHeadersInterceptor(headers));
        }
        return AircraftGrpcServiceGrpc.newBlockingStub(intercepted);
    }

    private Jwt jwtWithRoles(List<String> roles) {
        return Jwt
                .withTokenValue("mock-token")
                .header("alg", "RS256")
                .claim("preferred_username", "service-account-test")
                .claim("realm_access", Map.of("roles", roles))
                .build();
    }

    @Test
    void rejectsCallWithoutAuthorizationHeader() {
        StatusRuntimeException e = assertThrows(StatusRuntimeException.class, () ->
                stubWithToken(null).getAircraftByRegistration(
                        GetAircraftByRegistrationRequest.newBuilder().setRegistrationNumber("CS-TQA").build()
                )
        );
        assertEquals(Status.Code.UNAUTHENTICATED, e.getStatus().getCode());
    }

    @Test
    void rejectsCallWithoutServiceRole() {
        when(jwtDecoder.decode("user-token")).thenReturn(jwtWithRoles(List.of("FLIGHT_PLANNER")));

        StatusRuntimeException e = assertThrows(StatusRuntimeException.class, () ->
                stubWithToken("user-token").getAircraftByRegistration(
                        GetAircraftByRegistrationRequest.newBuilder().setRegistrationNumber("CS-TQA").build()
                )
        );
        assertEquals(Status.Code.PERMISSION_DENIED, e.getStatus().getCode());
    }

    @Test
    void returnsMappedAircraftWhenAuthorized() {
        when(jwtDecoder.decode("service-token")).thenReturn(jwtWithRoles(List.of("SERVICE")));

        AircraftRedis aircraft = new AircraftRedis();
        aircraft.setRegistrationNumber("CS-TQA");
        aircraft.setModelName("Airbus A320");
        aircraft.setStatus(AircraftAvailability.AVAILABLE);
        aircraft.setManufacturingDate(LocalDate.of(2021, 3, 15));
        aircraft.setTotalOperationalHours(1500.5);
        aircraft.setTotalFlightHours(1420.0);
        aircraft.setMeanRange(3200.0);

        when(aircraftSearchService.spotAircraftInHangar("CS-TQA")).thenReturn(Optional.of(aircraft));

        AircraftResponse response = stubWithToken("service-token").getAircraftByRegistration(
                GetAircraftByRegistrationRequest.newBuilder().setRegistrationNumber("CS-TQA").build()
        );

        assertEquals("CS-TQA", response.getRegistrationNumber());
        assertEquals("Airbus A320", response.getModelName());
        assertEquals("AVAILABLE", response.getStatus());
        assertTrue(response.getReadyForFlight());
        assertEquals("2021-03-15", response.getManufacturingDate());
        assertEquals(1500.5, response.getTotalOperationalHours());
        assertEquals(1420.0, response.getTotalFlightHours());
        assertEquals(3200.0, response.getMaximumRangeKm());
    }

    @Test
    void returnsNotFoundWhenAircraftDoesNotExist() {
        when(jwtDecoder.decode("service-token")).thenReturn(jwtWithRoles(List.of("SERVICE")));
        when(aircraftSearchService.spotAircraftInHangar("CS-XXX")).thenReturn(Optional.empty());

        StatusRuntimeException e = assertThrows(StatusRuntimeException.class, () ->
                stubWithToken("service-token").getAircraftByRegistration(
                        GetAircraftByRegistrationRequest.newBuilder().setRegistrationNumber("CS-XXX").build()
                )
        );
        assertEquals(Status.Code.NOT_FOUND, e.getStatus().getCode());
    }

    @Test
    void returnsInvalidArgumentWhenRegistrationIsBlank() {
        when(jwtDecoder.decode("service-token")).thenReturn(jwtWithRoles(List.of("SERVICE")));

        StatusRuntimeException e = assertThrows(StatusRuntimeException.class, () ->
                stubWithToken("service-token").getAircraftByRegistration(
                        GetAircraftByRegistrationRequest.newBuilder().setRegistrationNumber("   ").build()
                )
        );
        assertEquals(Status.Code.INVALID_ARGUMENT, e.getStatus().getCode());
    }
}
package com.sidis.routeservice.Route.infrastructure.grpc;

import com.sidis.routeservice.Route.infrastructure.security.KeycloakJwtConverter;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.stereotype.Component;

@Component
public class JwtGrpcServerInterceptor implements ServerInterceptor {
    public static final Metadata.Key<String> AUTHORIZATION_KEY = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);
    private static final String BEARER_PREFIX = "Bearer ";
    private static final String REQUIRED_AUTHORITY = "ROLE_SERVICE";
    private final JwtDecoder jwtDecoder;
    private final KeycloakJwtConverter jwtConverter = new KeycloakJwtConverter();

    public JwtGrpcServerInterceptor(JwtDecoder jwtDecoder) {
        this.jwtDecoder = jwtDecoder;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {

        String authHeader = headers.get(AUTHORIZATION_KEY);
        if (authHeader == null || !authHeader.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            call.close(Status.UNAUTHENTICATED.withDescription("Missing or malformed Authorization metadata"), new Metadata());
            return new ServerCall.Listener<>() {};
        }

        String token = authHeader.substring(BEARER_PREFIX.length()).trim();
        if (token.isEmpty()) {
            call.close(Status.UNAUTHENTICATED.withDescription("Empty Bearer token"), new Metadata());
            return new ServerCall.Listener<>() {};
        }

        try {
            Jwt jwt = jwtDecoder.decode(token);
            AbstractAuthenticationToken authentication = jwtConverter.convert(jwt);

            boolean hasServiceRole = authentication != null && authentication.getAuthorities().stream()
                    .anyMatch(authority -> REQUIRED_AUTHORITY.equals(authority.getAuthority()));

            if (!hasServiceRole) {
                call.close(Status.PERMISSION_DENIED.withDescription("Caller lacks required SERVICE role"), new Metadata());
                return new ServerCall.Listener<>() {};
            }
        } catch (JwtException e) {
            call.close(Status.UNAUTHENTICATED.withDescription("Invalid or expired JWT token"), new Metadata());
            return new ServerCall.Listener<>() {};
        }

        return next.startCall(call, headers);
    }
}
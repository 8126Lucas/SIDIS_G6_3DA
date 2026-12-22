package com.sidis.maintenanceservice.infrastructure.resilience;

import io.grpc.StatusRuntimeException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import javax.net.ssl.SSLException;
import java.util.function.Predicate;

public final class TransientReadFailure implements Predicate<Throwable> {
    @Override
    public boolean test(Throwable error) {
        if (error instanceof StatusRuntimeException rpc) {
            return switch (rpc.getStatus().getCode()) {
                case UNAVAILABLE, DEADLINE_EXCEEDED -> true;
                default -> false;
            };
        }
        if (error instanceof HttpServerErrorException http) {
            return switch (http.getStatusCode().value()) {
                case 500, 502, 503, 504 -> true;
                default -> false;
            };
        }
        return error instanceof ResourceAccessException io
                && !io.contains(SSLException.class) && !io.contains(InterruptedException.class);
    }
}

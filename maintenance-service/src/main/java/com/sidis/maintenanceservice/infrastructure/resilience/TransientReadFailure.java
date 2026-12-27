package com.sidis.maintenanceservice.infrastructure.resilience;

import io.grpc.StatusRuntimeException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;

import javax.net.ssl.SSLException;
import java.net.SocketTimeoutException;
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
        if (error instanceof ResourceAccessException io) {
            return !io.contains(SSLException.class) && !io.contains(InterruptedException.class);
        }
        return isBodyTimeout(error) || isMissingInstance(error);
    }

    // RestClient wraps timeouts after receiving the headers in a plain RestClientException.
    public static boolean isBodyTimeout(Throwable error) {
        return error instanceof RestClientException rest && rest.contains(SocketTimeoutException.class);
    }

    // BlockingLoadBalancerClient reports empty discovery with a generic IllegalStateException.
    public static boolean isMissingInstance(Throwable error) {
        return error instanceof IllegalStateException && error.getMessage() != null
                && error.getMessage().startsWith("No instances available for ");
    }
}

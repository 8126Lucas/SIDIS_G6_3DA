package com.sidis.maintenanceservice.infrastructure.grpc;

import io.grpc.Status;

import java.util.function.Predicate;

/** Exclude request and authorization failures from the availability calculation. */
public final class GrpcClientError implements Predicate<Throwable> {
    @Override
    public boolean test(Throwable error) {
        return switch (Status.fromThrowable(error).getCode()) {
            case INVALID_ARGUMENT, NOT_FOUND, ALREADY_EXISTS, FAILED_PRECONDITION,
                    OUT_OF_RANGE, UNAUTHENTICATED, PERMISSION_DENIED -> true;
            default -> false;
        };
    }
}

package com.sidis.routeservice.Route.infrastructure.grpc;

import com.sidis.grpc.route.GetAllRoutesRequest;
import com.sidis.grpc.route.GetAllRoutesResponse;
import com.sidis.grpc.route.GetRouteByIdRequest;
import com.sidis.grpc.route.RouteGrpcServiceGrpc;
import com.sidis.grpc.route.RouteResponse;
import com.sidis.routeservice.Route.application.RouteQueryService;
import com.sidis.routeservice.exceptions.DomainException;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class RouteGrpcServiceImpl extends RouteGrpcServiceGrpc.RouteGrpcServiceImplBase {
    private final RouteQueryService routeQueryService;
    private final RouteGrpcOutboundAdapter outboundAdapter;

    public RouteGrpcServiceImpl(RouteQueryService routeQueryService, RouteGrpcOutboundAdapter outboundAdapter) {
        this.routeQueryService = routeQueryService;
        this.outboundAdapter = outboundAdapter;
    }

    @Override
    public void getAllRoutes(GetAllRoutesRequest request, StreamObserver<GetAllRoutesResponse> responseObserver) {
        try {
            List<RouteResponse> routes = routeQueryService.findAll().stream()
                    .map(outboundAdapter::toProto)
                    .toList();

            GetAllRoutesResponse response = GetAllRoutesResponse.newBuilder()
                    .addAllRoutes(routes)
                    .build();

            responseObserver.onNext(response);
            responseObserver.onCompleted();
        } catch (Exception e) {
            responseObserver.onError(
                    Status.INTERNAL
                    .withDescription("Internal error retrieving routes")
                    .asRuntimeException()
            );
        }
    }

    @Override
    public void getRouteById(GetRouteByIdRequest request, StreamObserver<RouteResponse> responseObserver) {
        long routeId = request.getRouteId();
        if (routeId <= 0) {
            responseObserver.onError(
                    Status.INVALID_ARGUMENT
                    .withDescription("Route ID must be positive")
                    .asRuntimeException()
            );
            return;
        }

        try {
            routeQueryService
                    .getRouteById(routeId)
                    .map(outboundAdapter::toProto)
                    .ifPresentOrElse(
                            response -> {
                                responseObserver.onNext(response);
                                responseObserver.onCompleted();
                            },
                            () -> responseObserver.onError(
                                    Status.NOT_FOUND
                                    .withDescription("Route not found: " + routeId)
                                    .asRuntimeException()
                            )
                    );
        } catch (DomainException | IllegalArgumentException e) {
            responseObserver.onError(
                    Status.INVALID_ARGUMENT
                    .withDescription(e.getMessage())
                    .asRuntimeException()
            );
        } catch (Exception e) {
            responseObserver.onError(
                    Status.INTERNAL
                    .withDescription("Internal error retrieving route")
                    .asRuntimeException()
            );
        }
    }
}
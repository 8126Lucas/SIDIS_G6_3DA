package com.sidis.routeservice.Route.infrastructure.grpc;

import com.sidis.grpc.route.RouteResponse;
import com.sidis.routeservice.Route.domain.RouteReadModel;
import org.springframework.stereotype.Component;

@Component
public class RouteGrpcOutboundAdapter {
    public RouteResponse toProto(RouteReadModel route) {
        RouteResponse.Builder builder = RouteResponse.newBuilder();

        if (route.routeId() != null) {
            builder.setRouteId(route.routeId());
        }
        if (route.routeName() != null) {
            builder.setRouteName(route.routeName());
        }
        if (route.originAirport() != null && route.originAirport().iataCode() != null) {
            builder.setOriginAirportIata(route.originAirport().iataCode());
        }
        if (route.destinationAirport() != null && route.destinationAirport().iataCode() != null) {
            builder.setDestinationAirportIata(route.destinationAirport().iataCode());
        }
        if (route.distanceKm() != null) {
            builder.setDistanceKm(route.distanceKm());
        }
        if (route.routeRequirements() != null && route.routeRequirements().requiredCapacity() != null) {
            builder.setRequiredCapacity(route.routeRequirements().requiredCapacity());
        }
        return builder.build();
    }
}
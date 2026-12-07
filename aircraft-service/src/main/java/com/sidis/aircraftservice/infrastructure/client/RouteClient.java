package com.sidis.aircraftservice.infrastructure.client;

import java.util.List;

public interface RouteClient {
    List<RouteClientDTO> getAllRoutes();
    RouteClientDTO getRouteById(Long routeId);
    List<RouteClientDTO> getRoutesByAircraft(String registration);
}

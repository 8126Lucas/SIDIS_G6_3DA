package com.sidis.aircraftservice.infrastructure.client;

import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Arrays;
import java.util.List;

@Component
@Bulkhead(name = "routeRest")
@CircuitBreaker(name = "routeRest")
public class RouteRestClientService implements RouteClient {
    private final RestClient routeClient;

    public RouteRestClientService(RestClient.Builder globalBuilder) {
        this.routeClient = globalBuilder.baseUrl("http://route-service").build();
    }

    @Retry(name = "routeRest")
    public List<RouteClientDTO> getAllRoutes() {
        RouteClientDTO[] routes = routeClient.get()
                .uri("/api/routes")
                .retrieve()
                .body(RouteClientDTO[].class);
        return routes != null ? Arrays.asList(routes) : List.of();
    }

    @Retry(name = "routeRest")
    public RouteClientDTO getRouteById(Long routeId) {
        return routeClient.get()
                .uri("/api/routes/" + routeId)
                .retrieve()
                .body(RouteClientDTO.class);
    }

    @Retry(name = "routeRest")
    public List<RouteClientDTO> getRoutesByAircraft(String registration) {
        RouteClientDTO[] routes = routeClient.get()
                .uri("/api/routes/aircraft/" + registration)
                .retrieve()
                .body(RouteClientDTO[].class);

        return routes != null ? Arrays.asList(routes) : List.of();
    }
}

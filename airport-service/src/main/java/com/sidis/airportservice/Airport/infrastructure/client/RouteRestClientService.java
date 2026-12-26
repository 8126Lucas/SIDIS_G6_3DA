package com.sidis.airportservice.Airport.infrastructure.client;

import com.sidis.airportservice.Airport.infrastructure.client.route.RouteClientDTO;
import com.sidis.airportservice.Airport.infrastructure.client.route.RouteResponse;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.List;

@Component
@Bulkhead(name = "routeRest")
@CircuitBreaker(name = "routeRest")
public class RouteRestClientService {
    private final RestClient routesClient;

    public RouteRestClientService(@Qualifier("globalLoadBalancedBuilder") RestClient.Builder builder) {
        this.routesClient = builder.clone()
                .baseUrl("http://route-service")
                .build();
    }

    @Retry(name = "routeRest")
    public List<RouteResponse> findByOriginAirport_IataCodeOrDestinationAirport_IataCode(String origin, String destination) {
        List<RouteClientDTO> routes = routesClient.get()
                .uri(uriBuilder -> uriBuilder
                        .path("/api/routes")
                        .queryParam("origin", origin)
                        .queryParam("destination", destination)
                        .build())
                .retrieve()
                .body(new ParameterizedTypeReference<List<RouteClientDTO>>() {});

        if (routes == null) {
            return List.of();
        }

        return routes.stream()
                .map(RouteResponse::from)
                .toList();
    }

    @Retry(name = "routeRest")
    public List<RouteResponse> getRoutesFromAirport(String airportIataCode) {
        List<RouteClientDTO> routes = routesClient.get()
                .uri("/api/routes/from/{airportIataCode}", airportIataCode)
                .retrieve()
                .body(new ParameterizedTypeReference<List<RouteClientDTO>>() {});

        if (routes == null) {
            return List.of();
        }

        return routes.stream()
                .map(RouteResponse::from)
                .toList();
    }

    @Retry(name = "routeRest")
    public List<RouteResponse> getRoutes(){
        List<RouteClientDTO> routes = routesClient.get()
                .uri("/api/routes")
                .retrieve()
                .body(new ParameterizedTypeReference<List<RouteClientDTO>>() {});
        if (routes == null) {
            return List.of();
        }
        return routes.stream()
                .map(RouteResponse::from)
                .toList();
    }
}

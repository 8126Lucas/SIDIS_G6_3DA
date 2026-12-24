package com.sidis.flightservice.Flight.infrastructure.client;

import com.sidis.flightservice.Flight.infrastructure.client.route.RouteClientDTO;
import com.sidis.flightservice.Flight.infrastructure.client.route.RouteResponse;
import com.sidis.flightservice.Flight.infrastructure.client.route.UpdateRouteRequest;
import com.sidis.flightservice.exceptions.DomainException;
import io.github.resilience4j.bulkhead.annotation.Bulkhead;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.retry.annotation.Retry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Optional;

@Component
@Bulkhead(name = "routeRest")
@CircuitBreaker(name = "routeRest")
public class RouteRestClientService {
    private final RestClient routesClient;

    public RouteRestClientService(@Qualifier("globalLoadBalancedBuilder") RestClient.Builder globalBuilder) {
        this.routesClient = globalBuilder.clone()
                .baseUrl("http://route-service")
                .build();
    }

    @Retry(name = "routeRest")
    public List<RouteResponse> findByOriginAirport_IataCodeOrDestinationAirport_IataCode(String origin, String destination) {
        try {
            List<RouteClientDTO> routes = routesClient.get()
                    .uri(uriBuilder -> uriBuilder
                            .path("/api/routes")
                            .queryParam("origin", origin)
                            .queryParam("destination", destination)
                            .build())
                    .retrieve()
                    .body(new ParameterizedTypeReference<List<RouteClientDTO>>() {});
            return routes == null ? List.of() : routes.stream().map(RouteResponse::from).toList();
        } catch (HttpClientErrorException e) {
            throw new DomainException(e.getStatusText());
        }
    }

    @Retry(name = "routeRest")
    public List<RouteResponse> getRoutesFromAirport(String airportIataCode) {
        try {
            List<RouteClientDTO> routes = routesClient.get()
                    .uri("/api/routes/from/{airportIataCode}", airportIataCode)
                    .retrieve()
                    .body(new ParameterizedTypeReference<List<RouteClientDTO>>() {});
            return routes == null ? List.of() : routes.stream().map(RouteResponse::from).toList();
        } catch (HttpClientErrorException e) {
            throw new DomainException(e.getStatusText());
        }
    }

    @Retry(name = "routeRest")
    public List<RouteResponse> getRoutes(){
        try {
            List<RouteClientDTO> routes = routesClient.get()
                    .uri("/api/routes")
                    .retrieve()
                    .body(new ParameterizedTypeReference<List<RouteClientDTO>>() {});
            return routes == null ? List.of() : routes.stream().map(RouteResponse::from).toList();
        } catch (HttpClientErrorException e) {
            throw new DomainException(e.getStatusText());
        }
    }

    @Retry(name = "routeRest")
    public RouteResponse findByRouteId(Long routeId) {
        try {
            RouteClientDTO route = routesClient.get()
                    .uri("/api/routes/{routeId}", routeId)
                    .retrieve()
                    .body(new ParameterizedTypeReference<RouteClientDTO>() {});
            return route == null ? null : RouteResponse.from(route);
        } catch (HttpClientErrorException e) {
            throw new DomainException("Route does not exist or invalid state");
        }
    }

    public RouteResponse update(Long routeId, UpdateRouteRequest request) {
        try {
            return routesClient.patch()
                    .uri("/api/routes/{routeId}", routeId)
                    .body(request)
                    .retrieve()
                    .body(RouteResponse.class);
        } catch (HttpClientErrorException e) {
            throw new DomainException(e.getStatusText());
        }
    }
}
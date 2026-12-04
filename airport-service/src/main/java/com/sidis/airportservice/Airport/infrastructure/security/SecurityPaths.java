package com.sidis.airportservice.Airport.infrastructure.security;

/** Caminhos que não exigem token: health/métricas para o Prometheus e a documentação OpenAPI. */
final class SecurityPaths {

    static final String[] PUBLIC = {
            "/actuator/health", "/actuator/health/**", "/actuator/info", "/actuator/prometheus",
            "/api/docs/**", "/api/swagger-ui/**", "/swagger-ui/**", "/v3/api-docs/**",
            "/error"
    };

    private SecurityPaths() {
    }
}

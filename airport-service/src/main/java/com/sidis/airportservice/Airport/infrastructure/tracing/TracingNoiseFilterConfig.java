package com.sidis.airportservice.Airport.infrastructure.tracing;

import io.micrometer.observation.ObservationPredicate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.observation.ClientRequestObservationContext;
import org.springframework.http.server.observation.ServerRequestObservationContext;

/**
 * Tracing (ticket #60): deixa de fora do Jaeger o tráfego de infraestrutura, que de outro modo criava um
 * trace a cada poucos segundos e escondia os pedidos reais: scrapes e probes em {@code /actuator/**} e
 * heartbeats/registo no Eureka ({@code /eureka/**}). As tarefas agendadas e os spans internos do
 * Spring Security estão desligados por propriedade ({@code management.observations.enable.*}).
 */
@Configuration
public class TracingNoiseFilterConfig {

    @Bean
    public ObservationPredicate ignoreInfrastructureTraffic() {
        return (name, context) -> {
            if (context instanceof ServerRequestObservationContext server && server.getCarrier() != null) {
                return !server.getCarrier().getRequestURI().startsWith("/actuator");
            }
            if (context instanceof ClientRequestObservationContext client && client.getCarrier() != null) {
                return !client.getCarrier().getURI().getPath().contains("/eureka/");
            }
            return true;
        };
    }
}

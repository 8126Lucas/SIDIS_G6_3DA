package com.sidis.flightservice.Flight.infrastructure.client;

import com.sidis.flightservice.Flight.infrastructure.security.ServiceTokenInterceptor;
import com.sidis.flightservice.Flight.infrastructure.security.ServiceTokenProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestClient;

import java.time.Duration;

@Configuration
public class GlobalRestClientConfig {
    /**
     * Com o perfil "mtls" ativo, aisafe.mtls.client-bundle aponta para o SSL bundle "internal":
     * o cliente apresenta o certificado do serviço (emitido pela CA privada) e só confia nessa CA.
     * Sem o perfil (ex.: perfil test), as chamadas continuam em HTTP simples.
     */
    @Bean
    @LoadBalanced
    public RestClient.Builder globalLoadBalancedBuilder(ServiceTokenProvider serviceTokens,
                                                        SslBundles sslBundles,
                                                        @Value("${aisafe.mtls.client-bundle:}") String clientBundle) {
        ClientHttpRequestFactorySettings settings = ClientHttpRequestFactorySettings.defaults()
                .withConnectTimeout(Duration.ofSeconds(2))
                .withReadTimeout(Duration.ofSeconds(2));
        if (StringUtils.hasText(clientBundle)) {
            settings = settings.withSslBundle(sslBundles.getBundle(clientBundle));
        }
        return RestClient.builder()
                .requestFactory(ClientHttpRequestFactoryBuilder.httpComponents().build(settings))
                .requestInterceptor(new ServiceTokenInterceptor(serviceTokens));
    }
}

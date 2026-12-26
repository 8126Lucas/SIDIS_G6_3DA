package com.sidis.flightservice.Flight.infrastructure.client;

import com.sidis.flightservice.Flight.infrastructure.security.ServiceTokenInterceptor;
import com.sidis.flightservice.Flight.infrastructure.security.ServiceTokenProvider;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.web.client.RestClientBuilderConfigurer;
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
     * Com o perfil "mtls" ativo, aisafe.mtls.bundle aponta para o SSL bundle "internal":
     * o cliente apresenta o certificado do serviço (emitido pela CA privada) e só confia nessa CA.
     * Sem o perfil (ex.: perfil test), as chamadas continuam em HTTP simples.
     *
     * <p>Tracing (ticket #60): o builder parte do {@link RestClientBuilderConfigurer} do Spring Boot,
     * que aplica os customizers auto-configurados, entre eles o de observação. Assim cada chamada
     * interna gera um span de cliente e leva o header W3C {@code traceparent} ao serviço seguinte.
     * Sem o configurer (testes com contexto mínimo) o builder fica igual, só sem observação.</p>
     */
    @Bean
    @LoadBalanced
    public RestClient.Builder globalLoadBalancedBuilder(ServiceTokenProvider serviceTokens,
                                                        SslBundles sslBundles,
                                                        @Value("${aisafe.mtls.bundle:}") String clientBundle,
                                                        @Value("${aisafe.resilience.timeout}") Duration timeout,
                                                        ObjectProvider<RestClientBuilderConfigurer> bootConfigurer) {
        ClientHttpRequestFactorySettings settings = ClientHttpRequestFactorySettings.defaults()
                .withConnectTimeout(timeout)
                .withReadTimeout(timeout);
        if (StringUtils.hasText(clientBundle)) {
            settings = settings.withSslBundle(sslBundles.getBundle(clientBundle));
        }
        RestClient.Builder builder = bootConfigurer.getIfAvailable(RestClientBuilderConfigurer::new)
                .configure(RestClient.builder());
        return builder
                .requestFactory(ClientHttpRequestFactoryBuilder.httpComponents()
                        .withCustomizer(factory -> factory.setConnectionRequestTimeout(timeout))
                        .withHttpClientCustomizer(http -> http.disableAutomaticRetries())
                        .build(settings))
                .requestInterceptor(new ServiceTokenInterceptor(serviceTokens));
    }
}

package com.sidis.airportservice.Airport.infrastructure.client;

import com.sidis.airportservice.Airport.infrastructure.security.ServiceTokenInterceptor;
import com.sidis.airportservice.Airport.infrastructure.security.ServiceTokenProvider;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
public class GlobalRestClientConfig {
    @Bean
    @LoadBalanced
    public RestClient.Builder globalLoadBalancedBuilder(ServiceTokenProvider serviceTokens) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(2000);
        return RestClient.builder()
                .requestFactory(factory)
                .requestInterceptor(new ServiceTokenInterceptor(serviceTokens));
    }
}

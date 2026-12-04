package com.sidis.airportservice.Airport.infrastructure.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.oauth2.client.AuthorizedClientServiceOAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.InMemoryOAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientProviderBuilder;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.stereotype.Component;

/**
 * Obtém o token de serviço deste serviço no Keycloak (grant Client Credentials, client confidencial
 * {@code aisafe.security.client-id}). O token fica em cache até expirar e é renovado automaticamente.
 * <p>
 * Usado pelo {@link ServiceTokenInterceptor} nas chamadas REST internas e disponível para os
 * metadata das chamadas gRPC ({@code authorization: Bearer <token()>}).
 */
@Component
public class ServiceTokenProvider {

    static final String REGISTRATION_ID = "keycloak";

    private final AuthorizedClientServiceOAuth2AuthorizedClientManager manager;
    private final String clientId;

    public ServiceTokenProvider(@Value("${aisafe.security.token-uri}") String tokenUri,
                                @Value("${aisafe.security.client-id}") String clientId,
                                @Value("${aisafe.security.client-secret}") String clientSecret) {
        ClientRegistration registration = ClientRegistration.withRegistrationId(REGISTRATION_ID)
                .clientId(clientId)
                .clientSecret(clientSecret)
                .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                .tokenUri(tokenUri)
                .build();
        InMemoryClientRegistrationRepository registrations = new InMemoryClientRegistrationRepository(registration);
        this.manager = new AuthorizedClientServiceOAuth2AuthorizedClientManager(
                registrations, new InMemoryOAuth2AuthorizedClientService(registrations));
        this.manager.setAuthorizedClientProvider(
                OAuth2AuthorizedClientProviderBuilder.builder().clientCredentials().build());
        this.clientId = clientId;
    }

    public String token() {
        OAuth2AuthorizedClient client = manager.authorize(OAuth2AuthorizeRequest
                .withClientRegistrationId(REGISTRATION_ID)
                .principal(clientId)
                .build());
        if (client == null) {
            throw new IllegalStateException("Keycloak did not issue a service token for " + clientId);
        }
        return client.getAccessToken().getTokenValue();
    }
}

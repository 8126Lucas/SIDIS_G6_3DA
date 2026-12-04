package com.sidis.airportservice.Airport.infrastructure.security;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

import java.io.IOException;

/**
 * Junta o token de serviço (Client Credentials) às chamadas REST internas para outros serviços.
 * Se o pedido já trouxer um {@code Authorization} (o PeerForwarder reencaminha o token do
 * utilizador para outra instância do mesmo serviço), esse header é mantido.
 */
public class ServiceTokenInterceptor implements ClientHttpRequestInterceptor {

    private final ServiceTokenProvider tokens;

    public ServiceTokenInterceptor(ServiceTokenProvider tokens) {
        this.tokens = tokens;
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        if (!request.getHeaders().containsKey(HttpHeaders.AUTHORIZATION)) {
            request.getHeaders().setBearerAuth(tokens.token());
        }
        return execution.execute(request, body);
    }
}

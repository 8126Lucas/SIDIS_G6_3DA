package com.sidis.APIgateway.tracing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * Uma linha de log por pedido recebido pelo gateway (ticket #60), com o {@code traceId} do pedido no MDC
 * (propagação automática do contexto do Reactor): no Loki, a pesquisa por {@code trace_id} começa aqui.
 *
 * <p>Só regista método, caminho (sem query string), status e duração: nunca headers, tokens ou corpo
 * (RGPD). É o primeiro WebFilter, antes do Spring Security, para registar também os 401/403.
 * Os pedidos a {@code /actuator/**} ficam de fora.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AccessLogWebFilter implements WebFilter {

    private static final Logger log = LoggerFactory.getLogger(AccessLogWebFilter.class);

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        if (path.startsWith("/actuator")) {
            return chain.filter(exchange);
        }
        long start = System.nanoTime();
        return chain.filter(exchange)
                .doOnTerminate(() -> {
                    HttpStatusCode status = exchange.getResponse().getStatusCode();
                    log.info("HTTP {} {} -> {} ({} ms)", exchange.getRequest().getMethod(), path,
                            status == null ? "-" : status.value(), (System.nanoTime() - start) / 1_000_000);
                });
    }
}

package com.sidis.airportservice.Airport.infrastructure.tracing;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Uma linha de log por pedido HTTP recebido (ticket #60), escrita dentro do span do pedido: no Loki, a
 * pesquisa por {@code trace_id} mostra todos os serviços por onde o pedido passou.
 *
 * <p>Só regista método, caminho (sem query string), status e duração: nunca headers, tokens ou corpo
 * (RGPD). Corre logo a seguir ao filtro de observação e antes do Spring Security, para registar também
 * os 401/403. Os pedidos a {@code /actuator/**} (probes e Prometheus) ficam de fora.</p>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AccessLogFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AccessLogFilter.class);

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return request.getRequestURI().startsWith("/actuator");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long start = System.nanoTime();
        int status = 500;
        try {
            chain.doFilter(request, response);
            status = response.getStatus();
        } finally {
            log.info("HTTP {} {} -> {} ({} ms)", request.getMethod(), request.getRequestURI(), status,
                    (System.nanoTime() - start) / 1_000_000);
        }
    }
}

package com.sidis.flightservice;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * Acrescenta Deprecation (RFC 9745), Sunset (RFC 8594) e Link a todas as respostas da v2
 * Por ser adicionado apos a api-gateway, apenas se verificado e inserida a versao
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ApiV2DeprecationFilter extends OncePerRequestFilter {

    private static final String V2 = "/api/flights";
    private static final DateTimeFormatter HTTP_DATE = DateTimeFormatter
            .ofPattern("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .withZone(ZoneOffset.UTC);

    private final String deprecation;
    private final String sunset;

    public ApiV2DeprecationFilter(
            @Value("${sidis.api.v2.deprecation:2027-01-01T00:00:00Z}") String deprecation,
            @Value("${sidis.api.v2.sunset:2027-07-01T00:00:00Z}") String sunset) {
        this.deprecation = "@" + Instant.parse(deprecation).getEpochSecond();
        this.sunset = HTTP_DATE.format(Instant.parse(sunset));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (path.equals(V2) || path.startsWith(V2 + "/")) {
            response.setHeader("Deprecation", deprecation);
            response.setHeader("Sunset", sunset);
            response.setHeader("Link", "</api/v3/flights>; rel=\"successor-version\"");
        }
        chain.doFilter(request, response);
    }
}

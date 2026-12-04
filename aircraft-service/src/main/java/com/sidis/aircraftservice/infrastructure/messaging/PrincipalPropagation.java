package com.sidis.aircraftservice.infrastructure.messaging;

import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.boot.autoconfigure.amqp.RabbitTemplateCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Optional;

/**
 * Propaga o utilizador autenticado nas mensagens RabbitMQ (header {@value #X_PRINCIPAL}), para que
 * os consumidores da Saga e o event store saibam quem originou cada passo.
 * <p>
 * Publicar: o {@link RabbitTemplateCustomizer} abaixo junta o header a todas as mensagens enviadas
 * pelo RabbitTemplate auto-configurado quando há um utilizador autenticado no pedido.
 * Consumir: {@code @Header(name = PrincipalPropagation.X_PRINCIPAL, required = false) String principal}
 * num {@code @RabbitListener}, ou {@link #principalOf(MessageProperties)}.
 */
@Configuration
public class PrincipalPropagation {

    public static final String X_PRINCIPAL = "x-principal";

    @Bean
    public RabbitTemplateCustomizer principalHeaderCustomizer() {
        return template -> template.addBeforePublishPostProcessors(addPrincipalHeader());
    }

    public static MessagePostProcessor addPrincipalHeader() {
        return (Message message) -> {
            MessageProperties properties = message.getMessageProperties();
            if (properties.getHeader(X_PRINCIPAL) == null) {
                currentPrincipal().ifPresent(principal -> properties.setHeader(X_PRINCIPAL, principal));
            }
            return message;
        };
    }

    /** Nome do utilizador do pedido atual ({@code preferred_username} do JWT), se houver. */
    public static Optional<String> currentPrincipal() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return Optional.empty();
        }
        return Optional.ofNullable(authentication.getName());
    }

    public static Optional<String> principalOf(MessageProperties properties) {
        Object principal = properties.getHeader(X_PRINCIPAL);
        return principal == null ? Optional.empty() : Optional.of(principal.toString());
    }
}

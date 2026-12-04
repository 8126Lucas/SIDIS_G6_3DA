package com.sidis.flightservice.SecurityTest;

import com.sidis.flightservice.infrastructure.messaging.PrincipalPropagation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** WP4 (#58): o utilizador do pedido segue nas mensagens da Saga no header x-principal. */
class PrincipalPropagationTest {

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    private static Message publish() {
        return PrincipalPropagation.addPrincipalHeader().postProcessMessage(new Message(new byte[0], new MessageProperties()));
    }

    @Test
    void shouldAddAuthenticatedUserToMessage() {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "RS256").subject("uuid")
                .claim("preferred_username", "planner").issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build();
        SecurityContextHolder.getContext().setAuthentication(
                new JwtAuthenticationToken(jwt, AuthorityUtils.createAuthorityList("ROLE_FLIGHT_PLANNER"), "planner"));

        Message message = publish();

        assertEquals("planner", message.getMessageProperties().getHeader(PrincipalPropagation.X_PRINCIPAL));
        assertEquals(Optional.of("planner"), PrincipalPropagation.principalOf(message.getMessageProperties()));
    }

    @Test
    void shouldNotAddHeaderWithoutAuthenticatedUser() {
        assertNull(publish().getMessageProperties().getHeader(PrincipalPropagation.X_PRINCIPAL));

        SecurityContextHolder.getContext().setAuthentication(new AnonymousAuthenticationToken(
                "key", "anonymous", AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS")));
        assertNull(publish().getMessageProperties().getHeader(PrincipalPropagation.X_PRINCIPAL));
    }

    @Test
    void shouldKeepPrincipalAlreadyInMessage() {
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(
                Jwt.withTokenValue("t").header("alg", "RS256").subject("svc").build(),
                AuthorityUtils.createAuthorityList("ROLE_SERVICE"), "service-account-flight-service"));
        MessageProperties properties = new MessageProperties();
        properties.setHeader(PrincipalPropagation.X_PRINCIPAL, "planner");

        Message message = PrincipalPropagation.addPrincipalHeader().postProcessMessage(new Message(new byte[0], properties));

        assertEquals("planner", message.getMessageProperties().getHeader(PrincipalPropagation.X_PRINCIPAL));
    }
}

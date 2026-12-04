package com.sidis.maintenanceservice.SecurityTest;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Gera JWTs com o mesmo formato dos do Keycloak (iss, aud, exp, preferred_username, realm_access.roles),
 * assinados com uma chave RSA criada para os testes. Substitui o Keycloak nos testes de segurança.
 */
public final class TestJwts {

    public static final String ISSUER = "http://localhost:8180/realms/aisafe";
    private static final RSAKey KEY = generate();
    private static final RSAKey OTHER_KEY = generate();

    private TestJwts() {
    }

    public static RSAPublicKey publicKey() {
        try {
            return KEY.toRSAPublicKey();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Token válido durante 5 minutos, como o accessTokenLifespan do realm. */
    public static String token(String audience, String username, String... roles) {
        return sign(KEY, claims(ISSUER, audience, username, Instant.now().plusSeconds(300), roles));
    }

    public static String expired(String audience, String username, String... roles) {
        return sign(KEY, claims(ISSUER, audience, username, Instant.now().minusSeconds(600), roles));
    }

    public static String withIssuer(String issuer, String audience, String username, String... roles) {
        return sign(KEY, claims(issuer, audience, username, Instant.now().plusSeconds(300), roles));
    }

    /** Token com claims corretas mas assinado por uma chave que não é a do realm. */
    public static String signedByUnknownKey(String audience, String username, String... roles) {
        return sign(OTHER_KEY, claims(ISSUER, audience, username, Instant.now().plusSeconds(300), roles));
    }

    private static JWTClaimsSet claims(String issuer, String audience, String username, Instant expiresAt, String... roles) {
        Instant issuedAt = expiresAt.minusSeconds(300);
        return new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(List.of(audience))
                .subject(UUID.randomUUID().toString())
                .claim("preferred_username", username)
                .claim("realm_access", Map.of("roles", List.of(roles)))
                .issueTime(Date.from(issuedAt))
                .notBeforeTime(Date.from(issuedAt))
                .expirationTime(Date.from(expiresAt))
                .build();
    }

    private static String sign(RSAKey key, JWTClaimsSet claims) {
        try {
            SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }

    private static RSAKey generate() {
        try {
            return new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).generate();
        } catch (JOSEException e) {
            throw new IllegalStateException(e);
        }
    }
}

package com.sidis.aircraftservice.infrastructure.mtls;

import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * TLS no RabbitMQ (ticket #59) contra um broker real configurado com rabbitmq/20-tls.conf
 * e os certificados de pki/generate-certs.sh. Só corre quando MTLS_AMQP_HOST está definido
 * (job "mtls-tests" do CI); no resto dos builds fica ignorado.
 *
 * Variáveis: MTLS_AMQP_HOST, MTLS_AMQP_TLS_PORT (5671), MTLS_AMQP_PLAIN_PORT (5672),
 * RABBITMQ_USERNAME, RABBITMQ_PASSWORD, PKI_KEYSTORE_LOCATION, PKI_TRUSTSTORE_LOCATION, PKI_STORE_PASSWORD.
 */
@EnabledIfEnvironmentVariable(named = "MTLS_AMQP_HOST", matches = ".+")
class MtlsAmqpTest {

    private static final String HOST = System.getenv("MTLS_AMQP_HOST");
    private static final int TLS_PORT = Integer.parseInt(env("MTLS_AMQP_TLS_PORT", "5671"));
    private static final int PLAIN_PORT = Integer.parseInt(env("MTLS_AMQP_PLAIN_PORT", "5672"));

    @Test
    void plainAmqpConnectionIsRefused() {
        ConnectionFactory factory = factory(PLAIN_PORT);
        assertThrows(Exception.class, () -> factory.newConnection().close());
    }

    @Test
    void tlsConnectionWithoutClientCertificateIsRefused() throws Exception {
        ConnectionFactory factory = factory(TLS_PORT);
        factory.useSslProtocol(sslContext(null, trustManagers()));
        assertThrows(Exception.class, () -> factory.newConnection().close());
    }

    @Test
    void tlsConnectionWithCertificateFromAnotherCaIsRefused() throws Exception {
        TestPki rogue = new TestPki("Rogue CA");
        ConnectionFactory factory = factory(TLS_PORT);
        factory.useSslProtocol(sslContext(rogue.keyManagers(), trustManagers()));
        assertThrows(Exception.class, () -> factory.newConnection().close());
    }

    @Test
    void tlsConnectionWithServiceCertificateIsAccepted() throws Exception {
        ConnectionFactory factory = factory(TLS_PORT);
        factory.useSslProtocol(sslContext(keyManagers(), trustManagers()));
        factory.enableHostnameVerification();
        try (Connection connection = factory.newConnection()) {
            assertTrue(connection.isOpen());
        }
    }

    private static ConnectionFactory factory(int port) {
        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(HOST);
        factory.setPort(port);
        factory.setUsername(System.getenv("RABBITMQ_USERNAME"));
        factory.setPassword(System.getenv("RABBITMQ_PASSWORD"));
        factory.setConnectionTimeout(5000);
        factory.setHandshakeTimeout(5000);
        factory.setAutomaticRecoveryEnabled(false);
        return factory;
    }

    private static SSLContext sslContext(KeyManagerFactory keys, TrustManagerFactory trust) throws Exception {
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(keys == null ? null : keys.getKeyManagers(), trust.getTrustManagers(), null);
        return ctx;
    }

    private static KeyManagerFactory keyManagers() throws Exception {
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(load(System.getenv("PKI_KEYSTORE_LOCATION")), System.getenv("PKI_STORE_PASSWORD").toCharArray());
        return kmf;
    }

    private static TrustManagerFactory trustManagers() throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(load(System.getenv("PKI_TRUSTSTORE_LOCATION")));
        return tmf;
    }

    /** Lê um PKCS12 a partir de um caminho no formato do Spring ("file:/caminho") ou simples. */
    private static KeyStore load(String location) throws Exception {
        Path path = location.startsWith("file:") ? Path.of(URI.create(toUri(location))) : Path.of(location);
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(path)) {
            store.load(in, System.getenv("PKI_STORE_PASSWORD").toCharArray());
        }
        return store;
    }

    private static String toUri(String location) {
        String path = location.substring("file:".length()).replace('\\', '/');
        return "file://" + (path.startsWith("/") ? "" : "/") + path;
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}

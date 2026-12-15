package com.sidis.airportservice.infrastructure.mtls;

import com.sidis.airportservice.Airport.infrastructure.client.GlobalRestClientConfig;
import com.sidis.airportservice.Airport.infrastructure.security.ServiceTokenProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.autoconfigure.http.HttpMessageConvertersAutoConfiguration;
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.ServletWebServerFactoryAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

/**
 * mTLS nas chamadas REST internas (ticket #59), com a configuração real do perfil "mtls"
 * (application-mtls.properties: server.ssl.bundle=internal, server.ssl.client-auth=need)
 * e o RestClient real dos serviços (GlobalRestClientConfig).
 */
@SpringBootTest(classes = MtlsRestTest.TlsTestApp.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("mtls")
class MtlsRestTest {

    private static final TestPki GROUP_CA;
    private static final TestPki ROGUE_CA;
    private static final Path PKI_DIR;

    static {
        try {
            GROUP_CA = new TestPki("SIDIS test CA");
            ROGUE_CA = new TestPki("Rogue CA");
            PKI_DIR = Files.createTempDirectory("mtls-rest-test");
            GROUP_CA.writeKeyStore(PKI_DIR);
            GROUP_CA.writeTrustStore(PKI_DIR);
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** Os mesmos placeholders que o docker-compose preenche (PKI_*), aqui a apontar para a CA do teste. */
    @DynamicPropertySource
    static void pki(DynamicPropertyRegistry registry) {
        registry.add("PKI_KEYSTORE_LOCATION", () -> "file:" + PKI_DIR.resolve("keystore.p12"));
        registry.add("PKI_TRUSTSTORE_LOCATION", () -> "file:" + PKI_DIR.resolve("truststore.p12"));
        registry.add("PKI_STORE_PASSWORD", () -> TestPki.PASSWORD);
    }

    @LocalServerPort
    private int port;

    @Autowired
    private RestClient.Builder serviceRestClient;

    @MockitoBean
    private ServiceTokenProvider serviceTokens;

    @BeforeEach
    void serviceToken() {
        when(serviceTokens.token()).thenReturn("test-service-token");
    }

    @Test
    void requestWithoutClientCertificateIsRejected() throws Exception {
        HttpClient client = httpClient(GROUP_CA.clientContext(false));
        assertThrows(IOException.class, () -> client.send(ping(), HttpResponse.BodyHandlers.ofString()));
    }

    @Test
    void requestWithCertificateFromAnotherCaIsRejected() throws Exception {
        HttpClient client = httpClient(TestPki.clientContext(ROGUE_CA, GROUP_CA));
        assertThrows(IOException.class, () -> client.send(ping(), HttpResponse.BodyHandlers.ofString()));
    }

    @Test
    void requestWithValidCertificateReturns200() throws Exception {
        HttpResponse<String> response = httpClient(GROUP_CA.clientContext(true))
                .send(ping(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        assertEquals("pong", response.body());
    }

    @Test
    void plainHttpOnTheTlsPortIsRejected() throws Exception {
        HttpRequest plain = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mtls/ping")).build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(plain, HttpResponse.BodyHandlers.ofString());
        assertEquals(400, response.statusCode());
    }

    @Test
    void serviceRestClientPresentsItsCertificate() {
        String body = serviceRestClient.build().get()
                .uri("https://localhost:" + port + "/mtls/ping")
                .retrieve()
                .body(String.class);
        assertEquals("pong", body);
    }

    private HttpRequest ping() {
        return HttpRequest.newBuilder(URI.create("https://localhost:" + port + "/mtls/ping"))
                .timeout(Duration.ofSeconds(5))
                .build();
    }

    private static HttpClient httpClient(SSLContext sslContext) {
        return HttpClient.newBuilder().sslContext(sslContext).connectTimeout(Duration.ofSeconds(5)).build();
    }

    /** Contexto mínimo: servidor web + SSL bundles + o RestClient dos serviços (sem BD, Redis, RabbitMQ ou Eureka). */
    @SpringBootConfiguration
    @ImportAutoConfiguration({
            PropertyPlaceholderAutoConfiguration.class,
            SslAutoConfiguration.class,
            ServletWebServerFactoryAutoConfiguration.class,
            DispatcherServletAutoConfiguration.class,
            WebMvcAutoConfiguration.class,
            HttpMessageConvertersAutoConfiguration.class
    })
    @Import({GlobalRestClientConfig.class, TlsTestApp.PingController.class})
    static class TlsTestApp {
        @RestController
        static class PingController {
            @GetMapping("/mtls/ping")
            String ping() {
                return "pong";
            }
        }
    }
}

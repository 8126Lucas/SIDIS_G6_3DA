package com.sidis.flightservice.infrastructure.resilience;

import com.sidis.flightservice.Flight.infrastructure.client.GlobalRestClientConfig;
import com.sidis.flightservice.Flight.infrastructure.security.ServiceTokenProvider;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.PropertySource;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RestTimeoutTest {
    @TestConfiguration(proxyBeanMethods = false)
    @PropertySource("classpath:application.properties")
    static class Settings {}

    @Test
    void groupSixReadTimeoutStopsAnUnresponsiveDependency() {
        var tokens = mock(ServiceTokenProvider.class);
        when(tokens.token()).thenReturn("test-token");
        new ApplicationContextRunner()
                .withInitializer(context -> context.getBeanFactory()
                        .setConversionService(ApplicationConversionService.getSharedInstance()))
                .withUserConfiguration(Settings.class, GlobalRestClientConfig.class)
                .withBean(ServiceTokenProvider.class, () -> tokens)
                .withBean(SslBundles.class, () -> mock(SslBundles.class))
                .run(context -> {
                    assertEquals("900ms", context.getEnvironment().getRequiredProperty("aisafe.resilience.timeout"));
                    var client = context.getBean(RestClient.Builder.class).build();
                    verifyReadTimeout(client);
                });
    }

    private static void verifyReadTimeout(RestClient client) throws Exception {
        var received = new AtomicBoolean();
        var release = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/slow", exchange -> {
            try (exchange) {
                received.set(true);
                // Respond after the 900 ms deadline but before the previous two-second timeout.
                if (!release.await(1600, TimeUnit.MILLISECONDS)) {
                    exchange.sendResponseHeaders(204, -1);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/slow";
            var failure = assertThrows(ResourceAccessException.class,
                    () -> client.get().uri(url).retrieve().toBodilessEntity());
            assertTrue(received.get(), "The dependency must receive the request before the read times out");
            assertInstanceOf(SocketTimeoutException.class, failure.getMostSpecificCause());
        } finally {
            release.countDown();
            server.stop(0);
        }
    }
}

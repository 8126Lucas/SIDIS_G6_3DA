package com.sidis.routeservice.infrastructure.resilience;

import com.sidis.routeservice.Route.infrastructure.client.GlobalRestClientConfig;
import com.sidis.routeservice.Route.infrastructure.security.ServiceTokenProvider;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.convert.ApplicationConversionService;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.PropertySource;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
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

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(context -> context.getBeanFactory()
                    .setConversionService(ApplicationConversionService.getSharedInstance()))
            .withUserConfiguration(Settings.class, GlobalRestClientConfig.class)
            .withBean(ServiceTokenProvider.class, () -> mock(ServiceTokenProvider.class))
            .withBean(SslBundles.class, () -> mock(SslBundles.class));

    @Test
    void simpleFactoryApplies900msToConnectAndRead() {
        runner.run(context -> {
            var builder = context.getBean(RestClient.Builder.class);
            var factory = assertInstanceOf(SimpleClientHttpRequestFactory.class,
                    ReflectionTestUtils.getField(builder, "requestFactory"));
            // Inspect the prepared connection before any I/O. A real connect timeout depends on routing.
            var request = factory.createRequest(URI.create("http://127.0.0.1/"), HttpMethod.GET);
            var connection = assertInstanceOf(HttpURLConnection.class,
                    ReflectionTestUtils.getField(request, "connection"));
            assertEquals(900, connection.getConnectTimeout());
            assertEquals(900, connection.getReadTimeout());
        });
    }

    @Test
    void simpleClientTimesOutWhileWaitingForAResponse() {
        runner.run(context -> {
            when(context.getBean(ServiceTokenProvider.class).token()).thenReturn("test-token");
            var client = context.getBean(RestClient.Builder.class).build();
            var received = new AtomicBoolean();
            var release = new CountDownLatch(1);
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/slow", exchange -> {
                try (exchange) {
                    received.set(true);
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
        });
    }
}

package com.sidis.flightservice.infrastructure.resilience;

import io.github.resilience4j.core.functions.Either;
import io.github.resilience4j.retry.RetryRegistry;
import io.github.resilience4j.springboot3.retry.autoconfigure.RetryAutoConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.PropertySource;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;

import javax.net.ssl.SSLHandshakeException;
import java.net.SocketTimeoutException;
import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.*;

class RetryPolicyTest {
    @TestConfiguration(proxyBeanMethods = false)
    @PropertySource("classpath:application.properties")
    static class Settings {}

    @Test
    void groupSixAllowsOneRetryWithRandomizedExponentialBackoff() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RetryAutoConfiguration.class))
                .withUserConfiguration(Settings.class)
                .run(context -> {
                    var config = context.getBean(RetryRegistry.class).retry("routeRest").getRetryConfig();
                    assertEquals(2, config.getMaxAttempts());
                    var interval = config.getIntervalBiFunction();
                    var failure = Either.<Throwable, Object>left(new ResourceAccessException("offline"));
                    var waits = new HashSet<Long>();
                    for (int i = 0; i < 32; i++) {
                        long first = interval.apply(1, failure);
                        assertTrue(first >= 800 && first <= 1200);
                        waits.add(first);
                        // Check the multiplier without issuing a third request.
                        long second = interval.apply(2, failure);
                        assertTrue(second >= 1600 && second <= 2400);
                    }
                    assertTrue(waits.size() > 1, "The wait must include jitter");
                });
    }

    @Test
    void retriesTemporaryFailuresAndSkipsPermanentErrors() {
        var retry = new TransientReadFailure();
        assertTrue(retry.test(new ResourceAccessException("timeout", new SocketTimeoutException())));
        assertTrue(retry.test(new HttpServerErrorException(HttpStatus.SERVICE_UNAVAILABLE)));
        assertFalse(retry.test(new HttpServerErrorException(HttpStatus.NOT_IMPLEMENTED)));
        assertFalse(retry.test(new HttpClientErrorException(HttpStatus.BAD_REQUEST)));
        assertFalse(retry.test(new ResourceAccessException("TLS", new SSLHandshakeException("invalid certificate"))));
        assertFalse(retry.test(new IllegalArgumentException()));
    }
}

package io.github.joe830507.mercato.ordering.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.net.ServerSocket;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CheckoutRateLimiterTest {
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final CheckoutPolicy policy = new CheckoutPolicy(Duration.ofSeconds(30), Duration.ofMinutes(2), 50, true, 10);

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 200})
    void refusedSilentOrSlowRedisFailsOpen(int delay) throws Exception {
        try (ServerSocket server = new ServerSocket(0)) {
            int port = server.getLocalPort();
            if (delay < 0) {
                server.close();
            } else if (delay > 0) {
                Thread.startVirtualThread(() -> {
                    try (var connection = server.accept()) {
                        Thread.sleep(delay);
                        connection.getOutputStream().write("+OK\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                    } catch (Exception ignored) {
                        // The client may already have closed the timed-out connection.
                    }
                });
            }
            var limiter = new CheckoutRateLimiter("127.0.0.1", port, Clock.systemUTC(), policy, meters);
            try {
                long start = System.nanoTime();
                assertThat(limiter.allow("buyer", "key")).isTrue();
                long elapsed = System.nanoTime() - start;
                assertThat(elapsed).isLessThan(Duration.ofMillis(195).toNanos());
                assertThat(meters.counter("mercato_ordering_rate_limit_bypassed_total").count()).isOne();
            } finally {
                limiter.destroy();
            }
        }
    }

    @Test
    void windowExpiresAtExactlySixtySeconds() throws Exception {
        try (var redis = MercatoContainers.newRedisContainer()) {
            redis.start();
            var clock = new OrderingTestBase.MutableClock(Instant.EPOCH);
            var limiter = new CheckoutRateLimiter(redis.getHost(), redis.getMappedPort(6379), clock, policy, meters);
            try {
                for (int i = 0; i < 20; i++) {
                    double before = meters.counter("mercato_ordering_rate_limit_bypassed_total").count();
                    limiter.allow("warmup", "key");
                    if (before == meters.counter("mercato_ordering_rate_limit_bypassed_total").count()) {
                        break;
                    }
                }
                for (int i = 0; i < 10; i++) {
                    assertThat(limiter.allow("buyer", "key" + i)).isTrue();
                }
                assertThat(limiter.allow("buyer", "key0")).isTrue();
                assertThat(limiter.allow("buyer", "key10")).isFalse();
                clock.advanceMillis(59999);
                assertThat(limiter.allow("buyer", "key10")).isFalse();
                clock.advanceMillis(1);
                assertThat(limiter.allow("buyer", "key10")).isTrue();
            } finally {
                limiter.destroy();
            }
        }
    }
}

package io.github.joe830507.mercato.ordering.internal;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class CheckoutRateLimiter implements DisposableBean {
    private static final String SCRIPT = """
            local key = KEYS[1]
            redis.call('ZREMRANGEBYSCORE', key, '-inf', tonumber(ARGV[1]) - 60000)
            if redis.call('ZSCORE', key, ARGV[2]) then return 1 end
            if redis.call('ZCARD', key) >= tonumber(ARGV[3]) then return 0 end
            redis.call('ZADD', key, ARGV[1], ARGV[2])
            redis.call('EXPIRE', key, 60)
            return 1
            """;

    private final Clock clock;
    private final CheckoutPolicy policy;
    private final Counter bypassed;
    private final RedisClient client;
    private CompletableFuture<StatefulRedisConnection<String, String>> connection;

    CheckoutRateLimiter(@Value("${spring.data.redis.host}") String host,
                        @Value("${spring.data.redis.port}") int port,
                        Clock clock, CheckoutPolicy policy, MeterRegistry registry) {
        this.clock = clock;
        this.policy = policy;
        bypassed = registry.counter("mercato_ordering_rate_limit_bypassed_total");
        Duration budget = Duration.ofMillis(100);
        client = RedisClient.create(RedisURI.Builder.redis(host, port).withTimeout(budget).build());
        client.setOptions(ClientOptions.builder()
                .autoReconnect(false)
                .timeoutOptions(TimeoutOptions.enabled(budget))
                .socketOptions(SocketOptions.builder().connectTimeout(budget).build())
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .build());
        if (policy.rateLimitEnabled()) {
            connect();
        }
    }

    // Include DNS, the handshake and the script in one caller deadline. Share one in-flight connection.
    private synchronized CompletableFuture<StatefulRedisConnection<String, String>> connect() {
        if (connection == null || connection.isCompletedExceptionally()
                || (connection.isDone() && !connection.join().isOpen())) {
            connection = CompletableFuture.supplyAsync(client::connect, Thread::startVirtualThread);
        }
        return connection;
    }

    boolean allow(String buyer, String key) {
        if (!policy.rateLimitEnabled()) {
            return true;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
        try {
            var redis = connect().get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            var reply = redis.async().<Long>eval(SCRIPT, ScriptOutputType.INTEGER,
                    new String[]{"mercato:ratelimit:checkout:" + buyer},
                    Long.toString(clock.millis()), key, Integer.toString(policy.keysPerMinute()));
            return reply.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS) == 1;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception unavailable) {
            // Redis must never prevent checkout or expose the command arguments in logs.
        }
        bypassed.increment();
        return true;
    }

    @Override public void destroy() {
        client.shutdown();
    }
}

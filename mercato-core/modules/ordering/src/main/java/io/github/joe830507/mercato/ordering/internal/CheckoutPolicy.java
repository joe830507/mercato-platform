package io.github.joe830507.mercato.ordering.internal;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("mercato.ordering.checkout")
record CheckoutPolicy(Duration lease, Duration resumeWindow, int maxWaiters,
                      boolean rateLimitEnabled, int keysPerMinute) {
    CheckoutPolicy {
        if (!lease.isPositive() || !resumeWindow.isPositive() || maxWaiters < 1 || keysPerMinute < 1) {
            throw new IllegalArgumentException("Checkout settings must be positive");
        }
    }
}

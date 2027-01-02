package io.github.joe830507.mercato.cart.internal;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.SQLException;
import java.util.Locale;
import org.springframework.stereotype.Component;

/**
 * Counters of the cart module (docs/design/cart.md, section 10). All of them are registered at zero on startup.
 * Their labels never carry a buyer, cart, SKU or product.
 */
@Component
class CartMetrics {

    static final String REJECTIONS = "mercato_cart_rejections_total";
    static final String DEPENDENCY_FAILURES = "mercato_cart_dependency_failures_total";
    static final String LOCK_TIMEOUTS = "mercato_cart_lock_timeouts_total";
    static final String LATE_LOOKUPS = "mercato_cart_late_lookups_total";

    /** PostgreSQL {@code lock_not_available}: {@code lock_timeout} expired. */
    private static final String LOCK_TIMEOUT_SQL_STATE = "55P03";

    /** What the request does. */
    enum Operation {
        VIEW, ADD, UPDATE, REMOVE, CLEAR
    }

    enum Dependency {
        CATALOG, INVENTORY
    }

    /** Why a write was refused with {@code 409}. */
    enum Rejection {
        ITEM_UNAVAILABLE, DISTINCT_SKUS, QTY_PER_SKU
    }

    private final MeterRegistry registry;

    CartMetrics(MeterRegistry registry) {
        this.registry = registry;
        for (Rejection reason : Rejection.values()) {
            rejections(reason);
        }
        for (Dependency dependency : Dependency.values()) {
            for (Operation operation : new Operation[] {Operation.VIEW, Operation.ADD, Operation.UPDATE}) {
                dependencyFailures(dependency, operation);
            }
        }
        for (Operation operation : Operation.values()) {
            if (operation != Operation.VIEW) {
                lockTimeouts(operation);
            }
        }
        lateLookups();
    }

    void rejected(Rejection reason) {
        rejections(reason).increment();
    }

    void dependencyFailed(Dependency dependency, Operation operation) {
        dependencyFailures(dependency, operation).increment();
    }

    void lateLookup() {
        lateLookups().increment();
    }

    /** Counts {@code failure} if a lock timeout caused it. */
    void countLockTimeout(Operation operation, Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && LOCK_TIMEOUT_SQL_STATE.equals(sql.getSQLState())) {
                lockTimeouts(operation).increment();
                return;
            }
        }
    }

    private Counter rejections(Rejection reason) {
        return Counter.builder(REJECTIONS)
                .description("Cart writes refused because of the item or a limit")
                .tag("reason", label(reason))
                .register(registry);
    }

    private Counter dependencyFailures(Dependency dependency, Operation operation) {
        return Counter.builder(DEPENDENCY_FAILURES)
                .description("Cart requests answered with 503 because catalog or inventory failed")
                .tag("dependency", label(dependency))
                .tag("operation", label(operation))
                .register(registry);
    }

    private Counter lockTimeouts(Operation operation) {
        return Counter.builder(LOCK_TIMEOUTS)
                .description("Cart writes that gave up waiting for a lock")
                .tag("operation", label(operation))
                .register(registry);
    }

    private Counter lateLookups() {
        return Counter.builder(LATE_LOOKUPS)
                .description("Cart writes that had to look items up again under the lock")
                .register(registry);
    }

    private static String label(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }
}

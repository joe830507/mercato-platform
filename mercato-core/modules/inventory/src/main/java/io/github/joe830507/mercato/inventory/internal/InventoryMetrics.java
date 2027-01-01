package io.github.joe830507.mercato.inventory.internal;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.SQLException;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Counters of the inventory module (docs/design/inventory.md, section 10). All of them are registered
 * at zero on startup, so that an alert on an increase sees the first one. Their labels never carry a
 * SKU, checkout or actor.
 */
@Component
class InventoryMetrics {

    static final String ADJUSTMENTS_METRIC_NAME = "mercato_inventory_adjustments_total";
    static final String REJECTED_METRIC_NAME = "mercato_inventory_command_rejected_total";
    static final String LOCK_TIMEOUTS_METRIC_NAME = "mercato_inventory_lock_timeouts_total";

    /** PostgreSQL {@code lock_not_available}: {@code lock_timeout} expired. */
    private static final String LOCK_TIMEOUT_SQL_STATE = "55P03";

    /** Which kind of stock write had to give up. */
    enum Operation {
        RESERVE, COMMAND, ADJUST
    }

    private final MeterRegistry registry;
    private final int largeAdjustmentThreshold;

    InventoryMetrics(
            MeterRegistry registry,
            @Value("${mercato.inventory.large-adjustment-threshold:1000}") int largeAdjustmentThreshold
    ) {
        this.registry = registry;
        this.largeAdjustmentThreshold = largeAdjustmentThreshold;
        for (String direction : new String[] {"in", "out"}) {
            adjustments(direction, "normal");
            adjustments(direction, "large");
        }
        rejected("rejected");
        rejected("not_found");
        for (Operation operation : Operation.values()) {
            lockTimeouts(operation);
        }
    }

    /** Call only for an adjustment that changed stock; counted once its transaction commits. */
    void adjusted(int quantityDelta) {
        Counter counter = adjustments(
                quantityDelta > 0 ? "in" : "out",
                Math.abs(quantityDelta) >= largeAdjustmentThreshold ? "large" : "normal");
        afterCommit(counter::increment);
    }

    /** Counted once the event's transaction commits, so a redelivered event is not counted twice. */
    void commandRejected(boolean notFound) {
        Counter counter = rejected(notFound ? "not_found" : "rejected");
        afterCommit(counter::increment);
    }

    /** Counted at once if {@code failure} is a lock timeout: such a transaction never commits. */
    void countLockTimeout(Operation operation, Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && LOCK_TIMEOUT_SQL_STATE.equals(sql.getSQLState())) {
                lockTimeouts(operation).increment();
                return;
            }
        }
    }

    private Counter adjustments(String direction, String size) {
        return Counter.builder(ADJUSTMENTS_METRIC_NAME)
                .description("Stock adjustments that took effect")
                .tag("direction", direction)
                .tag("size", size)
                .register(registry);
    }

    private Counter rejected(String outcome) {
        return Counter.builder(REJECTED_METRIC_NAME)
                .description("Inventory commands refused because orders and inventory disagree")
                .tag("outcome", outcome)
                .register(registry);
    }

    private Counter lockTimeouts(Operation operation) {
        return Counter.builder(LOCK_TIMEOUTS_METRIC_NAME)
                .description("Stock writes that gave up waiting for a row lock")
                .tag("operation", operation.name().toLowerCase(Locale.ROOT))
                .register(registry);
    }

    private static void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}

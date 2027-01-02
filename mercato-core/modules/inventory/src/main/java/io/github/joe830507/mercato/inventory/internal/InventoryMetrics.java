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
    static final String ORPHAN_SCAN_METRIC_NAME = "mercato_inventory_orphan_scan_total";

    /** PostgreSQL {@code lock_not_available}: {@code lock_timeout} expired. */
    private static final String LOCK_TIMEOUT_SQL_STATE = "55P03";

    /** Which kind of stock write had to give up. */
    enum Operation {
        RESERVE, COMMAND, ADJUST
    }

    /** What the orphan scan did with a reservation. */
    enum OrphanResult {
        COMMITTED, RELEASED, CANCELLED, SKIPPED_PENDING, LOOKUP_FAILED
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
        for (OrphanResult result : OrphanResult.values()) {
            orphanScan(result);
        }
    }

    /** Call after the transaction that handled the reservations, if any, has committed. */
    void orphanScanned(OrphanResult result, int reservations) {
        orphanScan(result).increment(reservations);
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

    private Counter orphanScan(OrphanResult result) {
        return Counter.builder(ORPHAN_SCAN_METRIC_NAME)
                .description("Overdue HELD reservations handled by the orphan scan")
                .tag("result", result.name().toLowerCase(Locale.ROOT))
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

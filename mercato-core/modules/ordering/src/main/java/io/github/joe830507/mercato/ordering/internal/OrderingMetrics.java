package io.github.joe830507.mercato.ordering.internal;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Metrics for the ordering module (docs/design/ordering.md Section 12).
 * All counters are registered at zero on startup and incremented only after commit.
 * Labels never carry high-cardinality identifiers (buyerId, orderId, checkoutId, paymentId, skuId, orderNo).
 */
@Component
class OrderingMetrics {

    static final String TRANSITIONS_METRIC_NAME = "mercato_ordering_transitions_total";
    static final String TRANSITION_REJECTIONS_METRIC_NAME = "mercato_ordering_transition_rejections_total";
    static final String SCAN_LAST_SUCCESS_METRIC_NAME = "mercato_ordering_scan_last_success_epoch_seconds";
    static final String SCAN_FAILURES_METRIC_NAME = "mercato_ordering_scan_failures_total";
    static final String LOCK_TIMEOUTS_METRIC_NAME = "mercato_ordering_lock_timeouts_total";

    /** PostgreSQL {@code lock_not_available}: {@code lock_timeout} expired. */
    private static final String LOCK_TIMEOUT_SQL_STATE = "55P03";

    private static final String[] REJECTION_ACTIONS = {
            "cancel", "accept", "ship", "deliver", "confirm_receipt"
    };

    enum LockOperation {
        CHECKOUT, TRANSITION, PAYMENT
    }

    enum ScanJob {
        EXPIRY, AUTO_COMPLETE;

        String tagValue() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private final MeterRegistry registry;
    private final Map<ScanJob, AtomicReference<Double>> lastScanSuccess = new ConcurrentHashMap<>();

    OrderingMetrics(MeterRegistry registry) {
        this.registry = registry;
        for (String result : new String[]{"created", "item_unavailable", "price_changed", "out_of_stock",
                "replayed", "key_conflict", "in_progress", "rate_limited", "failed"}) {
            registry.counter("mercato_ordering_checkouts_total", "result", result);
        }
        for (String action : new String[]{"resumed", "restarted"}) {
            registry.counter("mercato_ordering_checkout_takeovers_total", "action", action);
        }
        for (String result : new String[]{"released", "already_ordered", "lease_lost", "failed"}) {
            registry.counter("mercato_ordering_checkout_compensations_total", "result", result);
        }
        for (String dependency : new String[]{"catalog", "inventory"}) {
            registry.counter("mercato_ordering_dependency_failures_total", "dependency", dependency);
        }
        for (OrderTrigger trigger : OrderTrigger.values()) {
            if (trigger != OrderTrigger.CHECKOUT) {
                transitions(trigger);
            }
        }
        for (String action : REJECTION_ACTIONS) {
            transitionRejections(action);
        }
        for (ScanJob job : ScanJob.values()) {
            scanFailures(job);
            AtomicReference<Double> ref = new AtomicReference<>(Double.NaN);
            lastScanSuccess.put(job, ref);
            Gauge.builder(SCAN_LAST_SUCCESS_METRIC_NAME, ref, AtomicReference::get)
                    .description("Epoch seconds of the last successful ordering scan round")
                    .tag("job", job.tagValue())
                    .register(registry);
        }
        for (LockOperation op : LockOperation.values()) {
            lockTimeouts(op);
        }
    }

    void checkout(String result) {
        registry.counter("mercato_ordering_checkouts_total", "result", result).increment();
    }

    void takeover(String action) {
        registry.counter("mercato_ordering_checkout_takeovers_total", "action", action).increment();
    }

    void compensation(String result) {
        registry.counter("mercato_ordering_checkout_compensations_total", "result", result).increment();
    }

    void dependencyFailure(String dependency) {
        registry.counter("mercato_ordering_dependency_failures_total", "dependency", dependency).increment();
    }

    void transitioned(OrderTrigger trigger) {
        Counter counter = transitions(trigger);
        afterCommit(counter::increment);
    }

    void transitionRejected(OrderTrigger trigger) {
        String action = trigger.rejectionAction();
        if (action == null) {
            return;
        }
        Counter counter = transitionRejections(action);
        afterCommit(counter::increment);
    }

    void scanSucceeded(ScanJob job, Instant completedAt) {
        lastScanSuccess.get(job).set((double) completedAt.getEpochSecond());
    }

    void scanFailed(ScanJob job) {
        scanFailures(job).increment();
    }

    void countLockTimeout(LockOperation operation, Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && LOCK_TIMEOUT_SQL_STATE.equals(sql.getSQLState())) {
                lockTimeouts(operation).increment();
                return;
            }
        }
    }

    private Counter transitions(OrderTrigger trigger) {
        return Counter.builder(TRANSITIONS_METRIC_NAME)
                .description("Committed order status transitions")
                .tag("trigger", trigger.name().toLowerCase(Locale.ROOT))
                .register(registry);
    }

    private Counter transitionRejections(String action) {
        return Counter.builder(TRANSITION_REJECTIONS_METRIC_NAME)
                .description("Rejected buyer or staff order transition attempts")
                .tag("action", action)
                .register(registry);
    }

    private Counter scanFailures(ScanJob job) {
        return Counter.builder(SCAN_FAILURES_METRIC_NAME)
                .description("Failed ordering scan rounds or individual items")
                .tag("job", job.tagValue())
                .register(registry);
    }

    private Counter lockTimeouts(LockOperation operation) {
        return Counter.builder(LOCK_TIMEOUTS_METRIC_NAME)
                .description("Ordering operations that gave up waiting for a row lock")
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

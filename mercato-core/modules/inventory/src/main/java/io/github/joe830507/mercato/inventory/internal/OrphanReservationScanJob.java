package io.github.joe830507.mercato.inventory.internal;

import io.github.joe830507.mercato.inventory.api.CheckoutOrderLookup;
import io.github.joe830507.mercato.inventory.api.CheckoutOrderState;
import io.github.joe830507.mercato.inventory.api.CommandResult;
import io.github.joe830507.mercato.inventory.internal.InventoryMetrics.OrphanResult;
import io.github.joe830507.mercato.inventory.internal.InventoryRepository.OrphanCandidate;
import io.github.joe830507.mercato.libs.observability.CorrelationId;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

/**
 * Settles reservations nobody will settle, such as when {@code ordering} crashed between reserving and
 * creating the order (docs/design/inventory.md, section 4.4). It asks what became of each overdue
 * {@code HELD} reservation's order and applies the matching command, which locks the reservation and
 * checks its status again, so an outdated answer or another instance cannot move stock twice.
 *
 * <p>Off by default. Switched on without a {@link CheckoutOrderLookup}, the application does not start.
 *
 * <p>Runs on its own thread, for the same reasons as {@link StockReconciliationJob}.
 */
@Component
@ConditionalOnProperty(name = "mercato.inventory.orphan-scan.enabled", havingValue = "true")
class OrphanReservationScanJob implements DisposableBean {

    static final int BATCH_SIZE = 100;
    static final Duration MIN_AGE = Duration.ofMinutes(45);
    static final Duration MIN_OVERDUE = Duration.ofMinutes(30);

    private static final Logger log = LoggerFactory.getLogger(OrphanReservationScanJob.class);

    private final CheckoutOrderLookup lookup;
    private final InventoryRepository repository;
    private final InventoryService inventory;
    private final InventoryMetrics metrics;
    private final Clock clock;
    private final Duration interval;
    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();

    OrphanReservationScanJob(
            CheckoutOrderLookup lookup,
            InventoryRepository repository,
            InventoryService inventory,
            InventoryMetrics metrics,
            Clock clock,
            @Value("${mercato.inventory.orphan-scan.interval:5m}") Duration interval
    ) {
        this.lookup = lookup;
        this.repository = repository;
        this.inventory = inventory;
        this.metrics = metrics;
        this.clock = clock;
        this.interval = interval;
        scheduler.setThreadNamePrefix("inventory-orphan-scan-");
        scheduler.setDaemon(true);
        scheduler.setAwaitTerminationMillis(TimeUnit.SECONDS.toMillis(5));
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        scheduler.initialize();
        scheduler.scheduleWithFixedDelay(this::scanSafely, scheduler.getClock().instant().plus(interval), interval);
    }

    /**
     * Goes once through every reservation that is due now. Pages continue after the last row read, so
     * the ones it skips do not hold back the ones behind them.
     */
    void scan() {
        Instant now = clock.instant();
        OrphanCandidate last = null;
        List<OrphanCandidate> page;
        // One ID for the round, so its log lines and ledger rows can be found together.
        try (MDC.MDCCloseable ignored = MDC.putCloseable(CorrelationId.MDC_KEY, CorrelationId.generate())) {
            do {
                page = repository.findOrphanCandidates(
                        now.minus(MIN_AGE), now.minus(MIN_OVERDUE), last, BATCH_SIZE);
                if (page.isEmpty()) {
                    return;
                }
                settle(page.stream().map(OrphanCandidate::checkoutId).toList());
                last = page.getLast();
            } while (page.size() == BATCH_SIZE && !Thread.currentThread().isInterrupted());
        }
    }

    private void settle(List<String> checkoutIds) {
        Map<String, CheckoutOrderState> states;
        try {
            states = Objects.requireNonNull(lookup.findStates(checkoutIds), "findStates returned null");
        } catch (RuntimeException ex) {
            metrics.orphanScanned(OrphanResult.LOOKUP_FAILED, checkoutIds.size());
            log.warn("Orphan scan skipped reservations, order lookup failed: checkout_ids={}, error={}",
                    checkoutIds, ex.getMessage(), ex);
            return;
        }
        List<String> unlisted = new ArrayList<>();
        List<String> pending = new ArrayList<>();
        for (String checkoutId : checkoutIds) {
            CheckoutOrderState state = states.get(checkoutId);
            if (state == null) {
                unlisted.add(checkoutId);
            } else if (state == CheckoutOrderState.PENDING_PAYMENT) {
                pending.add(checkoutId);
            } else {
                settleSafely(checkoutId, state);
            }
        }
        if (!unlisted.isEmpty()) {
            metrics.orphanScanned(OrphanResult.LOOKUP_FAILED, unlisted.size());
            log.warn("Orphan scan skipped reservations, order lookup did not list them: checkout_ids={}",
                    unlisted);
        }
        if (!pending.isEmpty()) {
            metrics.orphanScanned(OrphanResult.SKIPPED_PENDING, pending.size());
            log.warn("Orphan scan found orders still awaiting payment long after their deadline, "
                    + "check the expiry job of ordering: checkout_ids={}", pending);
        }
    }

    private void settleSafely(String checkoutId, CheckoutOrderState state) {
        try {
            switch (state) {
                case PAID -> record(checkoutId, state, inventory.commit(checkoutId), OrphanResult.COMMITTED);
                case CANCELLING, CANCELLED ->
                        record(checkoutId, state, inventory.cancelRestock(checkoutId), OrphanResult.CANCELLED);
                case EXPIRED, NOT_FOUND ->
                        record(checkoutId, state, inventory.release(checkoutId), OrphanResult.RELEASED);
                case PENDING_PAYMENT -> throw new IllegalStateException("Nothing to settle: " + checkoutId);
            }
        } catch (RuntimeException ex) {
            log.warn("Orphan scan failed, will retry next round: checkout_id={}, order_state={}, error={}",
                    checkoutId, state, ex.getMessage(), ex);
        }
    }

    /** Counts only what this scan changed; {@code UNCHANGED} means someone else got there first. */
    private void record(String checkoutId, CheckoutOrderState state, CommandResult result, OrphanResult counted) {
        switch (result.outcome()) {
            case APPLIED -> {
                metrics.orphanScanned(counted, 1);
                log.info("Orphan scan settled a reservation: checkout_id={}, order_state={}, status={}",
                        checkoutId, state, result.status());
            }
            case UNCHANGED -> {
            }
            default -> log.error("Orphan scan was refused, orders and inventory disagree: "
                            + "checkout_id={}, order_state={}, outcome={}, status={}",
                    checkoutId, state, result.outcome(), result.status());
        }
    }

    private void scanSafely() {
        try {
            scan();
        } catch (RuntimeException ex) {
            log.error("Orphan scan failed: error={}", ex.getMessage(), ex);
        }
    }

    @Override
    public void destroy() {
        scheduler.shutdown();
    }
}

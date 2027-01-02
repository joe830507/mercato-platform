package io.github.joe830507.mercato.inventory.internal;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.scheduling.support.CronTrigger;
import org.springframework.stereotype.Component;

/**
 * Checks that stock, ledger and {@code HELD} lines agree (docs/design/inventory.md, section 11): once a
 * day off-peak, and shortly after every startup, which covers upgrades and restored backups and gives
 * the last-success gauge a value. It only reports; repairing anything would destroy the evidence.
 *
 * <p>Runs on its own thread: {@code @Scheduled} methods share a single one, so a slow check would stop
 * the outbox relay. The scheduler is not a bean, because Spring would then use it for {@code @Scheduled}
 * too. Every instance checks the whole database: combine the gauges with {@code max}.
 */
@Component
class StockReconciliationJob implements DisposableBean {

    static final String MISMATCHED_METRIC_NAME = "mercato_inventory_reconcile_mismatched_skus";
    static final String LAST_SUCCESS_METRIC_NAME = "mercato_inventory_reconcile_last_success_epoch_seconds";
    static final int MAX_LOGGED_SKUS = 100;

    private static final Logger log = LoggerFactory.getLogger(StockReconciliationJob.class);

    private final InventoryRepository repository;
    private final Clock clock;
    private final Duration initialDelay;
    private final CronTrigger trigger;
    private final AtomicLong mismatchedSkus = new AtomicLong();
    private final AtomicLong lastSuccessEpochSeconds = new AtomicLong();
    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();

    StockReconciliationJob(
            InventoryRepository repository,
            Clock clock,
            MeterRegistry registry,
            @Value("${mercato.inventory.reconcile.initial-delay:1m}") Duration initialDelay,
            @Value("${mercato.inventory.reconcile.cron:0 0 3 * * *}") String cron,
            @Value("${mercato.inventory.reconcile.zone:Asia/Taipei}") ZoneId zone
    ) {
        this.repository = repository;
        this.clock = clock;
        this.initialDelay = initialDelay;
        this.trigger = new CronTrigger(cron, zone);
        Gauge.builder(MISMATCHED_METRIC_NAME, mismatchedSkus, AtomicLong::get)
                .description("SKUs that did not add up in the last reconciliation")
                .register(registry);
        Gauge.builder(LAST_SUCCESS_METRIC_NAME, lastSuccessEpochSeconds, AtomicLong::get)
                .description("When a reconciliation last completed, 0 if none has since startup")
                .register(registry);
        scheduler.setThreadNamePrefix("inventory-reconcile-");
        scheduler.setDaemon(true);
        scheduler.setAwaitTerminationMillis(TimeUnit.SECONDS.toMillis(5));
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        scheduler.initialize();
        scheduler.schedule(this::reconcileSafely, scheduler.getClock().instant().plus(initialDelay));
        scheduler.schedule(this::reconcileSafely, trigger);
    }

    /** Checks the whole database now; the gauges keep their values if it fails. */
    void reconcile() {
        Map<String, StringBuilder> findings = new LinkedHashMap<>();
        List<InventoryRepository.StockMismatch> mismatches = repository.findStockMismatches();
        for (InventoryRepository.StockMismatch mismatch : mismatches) {
            describe(findings, mismatch.skuId()).append(" available_qty=").append(mismatch.availableQty())
                    .append(" ledger_available=").append(mismatch.ledgerAvailable())
                    .append(" reserved_qty=").append(mismatch.reservedQty())
                    .append(" ledger_reserved=").append(mismatch.ledgerReserved())
                    .append(" held=").append(mismatch.held());
        }
        for (InventoryRepository.LedgerBreak broken : repository.findLedgerBreaks()) {
            describe(findings, broken.skuId()).append(" first_broken_movement_id=").append(broken.movementId())
                    .append(" available_before=").append(broken.availableBefore())
                    .append(" previous_available=").append(broken.previousAvailable())
                    .append(" reserved_before=").append(broken.reservedBefore())
                    .append(" previous_reserved=").append(broken.previousReserved());
        }
        mismatchedSkus.set(findings.size());
        lastSuccessEpochSeconds.set(clock.instant().getEpochSecond());
        if (findings.isEmpty()) {
            log.info("Stock reconciliation found no mismatch");
            return;
        }
        log.error("Stock reconciliation mismatch: skus={}, logged={}",
                findings.size(), Math.min(findings.size(), MAX_LOGGED_SKUS));
        findings.entrySet().stream()
                .limit(MAX_LOGGED_SKUS)
                .forEach(finding -> log.error("Stock reconciliation mismatch: sku_id={}{}",
                        finding.getKey(), finding.getValue()));
    }

    private static StringBuilder describe(Map<String, StringBuilder> findings, String skuId) {
        return findings.computeIfAbsent(skuId, ignored -> new StringBuilder());
    }

    private void reconcileSafely() {
        try {
            reconcile();
        } catch (RuntimeException ex) {
            log.error("Stock reconciliation failed: error={}", ex.getMessage(), ex);
        }
    }

    @Override
    public void destroy() {
        scheduler.shutdown();
    }
}

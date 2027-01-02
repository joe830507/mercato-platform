package io.github.joe830507.mercato.payment.internal;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Observability metrics for refund execution and backlog health (docs/design/payment.md §14).
 *
 * <p>All counters are registered at zero on startup and incremented only after transaction commit.
 * Labels never carry high-cardinality identifiers (paymentId, refundId, checkoutId, orderId, buyerId).
 * Backlog gauges are sampled on a dedicated daemon thread every {@code mercato.payment.metrics-sample-interval}
 * and return {@code NaN} before the first sample or when stale.
 */
@Component
class PaymentRefundMetrics implements DisposableBean {

    static final String REFUNDS_TOTAL = "mercato_payment_refunds_total";
    static final String REVIEWS_TOTAL = "mercato_payment_reviews_total";
    static final String REFUNDS_MANUAL_REVIEW = "mercato_payment_refunds_manual_review";
    static final String OLDEST_REFUND_SECONDS = "mercato_payment_oldest_refund_seconds";
    static final String JOB_LAST_SUCCESS_EPOCH_SECONDS = "mercato_payment_job_last_success_epoch_seconds";
    static final String JOB_FAILURES_TOTAL = "mercato_payment_job_failures_total";

    static final String JOB_REFUND = "refund";

    private static final int STALE_AFTER_INTERVALS = 3;
    private static final Logger log = LoggerFactory.getLogger(PaymentRefundMetrics.class);

    private static final String[] REFUND_RESULTS = {
            "completed", "retry", "manual_review", "manual_settled", "lease_lost"
    };

    private static final String[] REFUND_REVIEW_REASONS = {
            "AMOUNT_MISMATCH", "PROVIDER_SUCCESS_AFTER_MANUAL", "FAILED_AFTER_SUCCESS"
    };

    private record BacklogSample(Instant takenAt, double manualReviewCount, double oldestUnfinishedSeconds) {
    }

    private final RefundRepository repository;
    private final Clock clock;
    private final Duration sampleInterval;
    private final TransactionTemplate readTransaction;
    private final MeterRegistry registry;
    private final ScheduledExecutorService samplerExecutor;
    private final AtomicReference<Double> refundJobLastSuccess = new AtomicReference<>(Double.NaN);
    private volatile BacklogSample latestBacklog;

    PaymentRefundMetrics(
            RefundRepository repository,
            Clock clock,
            MeterRegistry registry,
            PlatformTransactionManager transactionManager,
            @Value("${mercato.payment.metrics-sample-interval:30s}") Duration sampleInterval) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.registry = Objects.requireNonNull(registry, "registry");
        this.sampleInterval = Objects.requireNonNull(sampleInterval, "sampleInterval");
        if (sampleInterval.isZero() || sampleInterval.isNegative()) {
            throw new IllegalArgumentException("mercato.payment.metrics-sample-interval must be positive");
        }
        this.readTransaction = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager"));
        this.readTransaction.setReadOnly(true);
        this.readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        this.samplerExecutor = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("payment-refund-metrics").factory());

        for (String result : REFUND_RESULTS) {
            refundCounter(result);
        }
        for (String reason : REFUND_REVIEW_REASONS) {
            reviewCounter(reason);
        }
        jobFailureCounter(JOB_REFUND);

        Gauge.builder(JOB_LAST_SUCCESS_EPOCH_SECONDS, refundJobLastSuccess, AtomicReference::get)
                .description("Epoch seconds of the last successful payment background job round")
                .tag("job", JOB_REFUND)
                .register(registry);

        Gauge.builder(REFUNDS_MANUAL_REVIEW, this, m -> {
                    BacklogSample sample = m.currentSample();
                    return sample == null ? Double.NaN : sample.manualReviewCount();
                })
                .description("Number of refunds currently in MANUAL_REVIEW")
                .register(registry);

        Gauge.builder(OLDEST_REFUND_SECONDS, this, m -> {
                    BacklogSample sample = m.currentSample();
                    return sample == null ? Double.NaN : sample.oldestUnfinishedSeconds();
                })
                .description("Age in seconds of the oldest unfinished refund not in MANUAL_REVIEW")
                .register(registry);
    }

    @EventListener(ApplicationReadyEvent.class)
    void startSampling() {
        samplerExecutor.scheduleWithFixedDelay(
                this::sampleSafely, 0, sampleInterval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Samples refund backlog gauges from the database now. */
    void sample() {
        Instant now = clock.instant();
        RefundRepository.RefundBacklogSnapshot snapshot = Objects.requireNonNull(readTransaction.execute(tx -> {
            repository.limitQueryWait();
            return repository.readBacklogSnapshot();
        }));
        double oldestSeconds = snapshot.oldestUnfinishedCreatedAt()
                .map(createdAt -> Math.max(0.0, Duration.between(createdAt, now).toMillis() / 1000.0))
                .orElse(0.0);
        latestBacklog = new BacklogSample(now, snapshot.manualReviewCount(), oldestSeconds);
    }

    void recordRefundResult(String result) {
        Counter counter = refundCounter(result);
        afterCommit(counter::increment);
    }

    void recordLeaseLostImmediately() {
        refundCounter("lease_lost").increment();
    }

    void recordReview(String reason) {
        Counter counter = reviewCounter(reason);
        afterCommit(counter::increment);
    }

    void recordRefundJobSucceeded(Instant completedAt) {
        refundJobLastSuccess.set((double) completedAt.getEpochSecond());
    }

    void recordRefundJobFailed() {
        jobFailureCounter(JOB_REFUND).increment();
    }

    private BacklogSample currentSample() {
        BacklogSample sample = latestBacklog;
        if (sample == null) {
            return null;
        }
        Duration age = Duration.between(sample.takenAt(), clock.instant());
        return age.compareTo(sampleInterval.multipliedBy(STALE_AFTER_INTERVALS)) > 0 ? null : sample;
    }

    private void sampleSafely() {
        try {
            sample();
        } catch (RuntimeException ex) {
            log.warn("Sampling payment refund backlog metrics failed: exceptionType={}", ex.getClass().getName());
        }
    }

    private Counter refundCounter(String result) {
        return Counter.builder(REFUNDS_TOTAL)
                .description("Refund execution outcomes")
                .tag("result", result)
                .register(registry);
    }

    private Counter reviewCounter(String reason) {
        return Counter.builder(REVIEWS_TOTAL)
                .description("Payments and refunds flagged for manual review")
                .tag("reason", reason)
                .register(registry);
    }

    private Counter jobFailureCounter(String job) {
        return Counter.builder(JOB_FAILURES_TOTAL)
                .description("Failed payment background job rounds")
                .tag("job", job)
                .register(registry);
    }

    private static void afterCommit(Runnable action) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                new org.springframework.transaction.support.TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        action.run();
                    }
                });
    }

    @Override
    public void destroy() {
        samplerExecutor.shutdownNow();
    }
}

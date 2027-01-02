package io.github.joe830507.mercato.ordering.internal;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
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
 * How long the oldest overdue {@code PENDING_PAYMENT} order has been past its payment deadline
 * (docs/design/ordering.md Section 12). Reports {@code 0} when none are overdue.
 *
 * <p>Sampled every {@code mercato.ordering.metrics-sample-interval} on its own daemon thread, never
 * when a gauge is scraped. Before the first sample, and once sampling has failed for three intervals,
 * the gauge reports {@code NaN} so a stale value is not mistaken for live health.
 *
 * <p>Every instance reports the whole table: combine across instances with {@code max}, not {@code sum}.
 */
@Component
class OverduePendingMetrics implements DisposableBean {

    static final String METRIC_NAME = "mercato_ordering_overdue_pending_seconds";

    private static final int STALE_AFTER_INTERVALS = 3;
    private static final Logger log = LoggerFactory.getLogger(OverduePendingMetrics.class);

    private record Sample(Instant takenAt, double oldestOverdueSeconds) {
    }

    private final OrderRepository repository;
    private final Clock clock;
    private final Duration interval;
    private final TransactionTemplate readTransaction;
    private final ScheduledExecutorService executor;
    private volatile Sample latest;

    OverduePendingMetrics(
            OrderRepository repository,
            Clock clock,
            MeterRegistry registry,
            PlatformTransactionManager transactionManager,
            @Value("${mercato.ordering.metrics-sample-interval:30s}") Duration interval
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.interval = Objects.requireNonNull(interval, "interval must not be null");
        if (interval.isNegative() || interval.isZero()) {
            throw new IllegalArgumentException("mercato.ordering.metrics-sample-interval must be positive");
        }
        this.readTransaction = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
        this.readTransaction.setReadOnly(true);
        this.readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);

        this.executor = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("ordering-overdue-metrics").factory());

        Gauge.builder(METRIC_NAME, this, metrics -> {
                    Sample sample = metrics.latest;
                    boolean stale = sample == null
                            || Duration.between(sample.takenAt(), metrics.clock.instant())
                                    .compareTo(metrics.interval.multipliedBy(STALE_AFTER_INTERVALS)) > 0;
                    return stale ? Double.NaN : sample.oldestOverdueSeconds();
                })
                .description("How long the oldest overdue PENDING_PAYMENT order is past its payment deadline")
                .register(registry);
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        executor.scheduleWithFixedDelay(this::sampleSafely, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Samples the oldest overdue {@code PENDING_PAYMENT} order from the database now. */
    void sample() {
        Instant now = clock.instant();
        double oldestSeconds = Objects.requireNonNull(readTransaction.execute(tx -> {
            repository.limitQueryWait();
            return repository.findOldestOverduePendingDeadline(now)
                    .map(deadline -> Math.max(0.0, Duration.between(deadline, now).toMillis() / 1000.0))
                    .orElse(0.0);
        }));
        latest = new Sample(now, oldestSeconds);
    }

    private void sampleSafely() {
        try {
            sample();
        } catch (RuntimeException ex) {
            log.warn("Sampling overdue pending orders failed: error={}", ex.getMessage(), ex);
        }
    }

    @Override
    public void destroy() {
        executor.shutdownNow();
    }
}

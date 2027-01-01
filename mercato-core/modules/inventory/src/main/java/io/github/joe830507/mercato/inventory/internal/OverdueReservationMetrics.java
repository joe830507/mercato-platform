package io.github.joe830507.mercato.inventory.internal;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.ToDoubleFunction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Reservations still {@code HELD} after their payment deadline: how many, and how long the oldest of
 * them has been overdue (0 without one).
 *
 * <p>The database is queried every {@code mercato.inventory.metrics-sample-interval}, never when a gauge
 * is read. Before the first sample, and once samples have failed for three intervals, the gauges read
 * NaN so that an old value does not pass for the current one.
 *
 * <p>Every instance reports the whole table: combine them with {@code max}, not {@code sum}.
 */
@Component
class OverdueReservationMetrics implements DisposableBean {

    static final String COUNT_METRIC_NAME = "mercato_inventory_overdue_held_reservations";
    static final String OLDEST_METRIC_NAME = "mercato_inventory_oldest_overdue_held_seconds";

    private static final int STALE_AFTER_INTERVALS = 3;
    private static final Logger log = LoggerFactory.getLogger(OverdueReservationMetrics.class);

    private record Sample(Instant takenAt, long count, double oldestSeconds) {
    }

    private final InventoryRepository repository;
    private final Clock clock;
    private final Duration interval;
    private final ScheduledExecutorService executor;
    private volatile Sample latest;

    OverdueReservationMetrics(
            InventoryRepository repository,
            Clock clock,
            MeterRegistry registry,
            @Value("${mercato.inventory.metrics-sample-interval:30s}") Duration interval
    ) {
        this.repository = repository;
        this.clock = clock;
        this.interval = interval;
        // Its own thread: @Scheduled methods share one, and a slow query there would delay the relay.
        this.executor = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("inventory-overdue-metrics").factory());
        register(registry, COUNT_METRIC_NAME, "HELD reservations past their payment deadline", Sample::count);
        register(registry, OLDEST_METRIC_NAME, "How long the oldest overdue HELD reservation is past its deadline",
                Sample::oldestSeconds);
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        executor.scheduleWithFixedDelay(this::sampleSafely, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Reads the overdue reservations from the database now. */
    void sample() {
        Instant now = clock.instant();
        InventoryRepository.Overdue overdue = repository.findOverdueHeld(now);
        double oldestSeconds = overdue.oldestDeadline()
                .map(deadline -> Duration.between(deadline, now).toMillis() / 1000.0)
                .orElse(0.0);
        latest = new Sample(now, overdue.count(), oldestSeconds);
    }

    private void sampleSafely() {
        try {
            sample();
        } catch (RuntimeException ex) {
            log.warn("Sampling the overdue reservations failed: error={}", ex.getMessage(), ex);
        }
    }

    private void register(
            MeterRegistry registry, String name, String description, ToDoubleFunction<Sample> value) {
        Gauge.builder(name, this, metrics -> {
                    Sample sample = metrics.latest;
                    boolean stale = sample == null || Duration.between(sample.takenAt(), metrics.clock.instant())
                            .compareTo(metrics.interval.multipliedBy(STALE_AFTER_INTERVALS)) > 0;
                    return stale ? Double.NaN : value.applyAsDouble(sample);
                })
                .description(description)
                .register(registry);
    }

    @Override
    public void destroy() {
        executor.shutdownNow();
    }
}

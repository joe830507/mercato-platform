package io.github.joe830507.mercato.search.internal;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * How long a catalog change takes to reach the index: from the event's {@code occurredAt} until the write
 * is committed. Only events that changed the index are measured, so duplicates, outdated events and
 * rebuilds are not.
 */
@Component
class IndexDelayMetrics {

    static final String DELAY_METRIC_NAME = "mercato_search_index_delay_seconds";

    private final Clock clock;
    private final Timer delay;

    IndexDelayMetrics(MeterRegistry registry, Clock clock) {
        this.clock = clock;
        this.delay = Timer.builder(DELAY_METRIC_NAME)
                .description("Time from a catalog event to the committed index write")
                .publishPercentileHistogram()
                .serviceLevelObjectives(Duration.ofSeconds(5))
                .minimumExpectedValue(Duration.ofMillis(10))
                .maximumExpectedValue(Duration.ofMinutes(5))
                .register(registry);
    }

    /** Call inside the transaction that writes the index; nothing is recorded if it rolls back. */
    void recordOnCommit(Instant occurredAt) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                Duration elapsed = Duration.between(occurredAt, clock.instant());
                // Another instance's clock may be ahead of this one's.
                delay.record(elapsed.isNegative() ? Duration.ZERO : elapsed);
            }
        });
    }
}

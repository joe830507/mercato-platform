package io.github.joe830507.mercato.ordering.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * Verifies {@code mercato_ordering_overdue_pending_seconds} sampling, zero-overdue reporting,
 * oldest overdue calculation, and stale-to-NaN fallback (docs/design/ordering.md Section 12).
 */
class OverduePendingMetricsTest extends OrderingTestBase {

    @Test
    void reportsNaNBeforeFirstSampleZeroWhenNoneOverdueOldestSecondsAndNaNWhenStale() {
        // Use a far-past timestamp window so orders seeded by other test classes in the shared DB are not overdue yet
        Instant t0 = Instant.parse("2025-01-01T00:00:00Z");
        clock.set(t0);

        Duration interval = Duration.ofSeconds(30);
        OverduePendingMetrics overdueMetrics = new OverduePendingMetrics(
                repository, clock, meterRegistry, TRANSACTIONS, interval);

        // Before first sample: NaN
        assertThat(gaugeValue()).isNaN();

        // First sample with no overdue PENDING_PAYMENT orders: 0.0
        overdueMetrics.sample();
        assertThat(gaugeValue()).isEqualTo(0.0);

        // Seed two orders with different deadlines; advance clock past both
        Instant deadlineOldest = t0.plus(Duration.ofMinutes(15));
        Instant deadlineNewer = t0.plus(Duration.ofMinutes(20));
        SeededOrder oldestOrder = seedPendingOrder(t0, deadlineOldest);
        SeededOrder newerOrder = seedPendingOrder(t0, deadlineNewer);

        // Advance clock to 45.5 seconds past oldestOrder's deadline (newerOrder not yet overdue)
        clock.set(deadlineOldest.plusMillis(45_500));
        overdueMetrics.sample();
        assertThat(gaugeValue()).isEqualTo(45.5);

        // Expire the oldest order; now neither is overdue -> back to 0.0
        assertThat(stateMachine.transition(OrderTransitionRequest.paymentTimeout(oldestOrder.orderId(), "corr-exp1"))
                .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
        overdueMetrics.sample();
        assertThat(gaugeValue()).isEqualTo(0.0);

        // Advance past newerOrder's deadline by 12 seconds -> reports 12.0
        clock.set(deadlineNewer.plusSeconds(12));
        overdueMetrics.sample();
        assertThat(gaugeValue()).isEqualTo(12.0);

        // Within 3 intervals without a new sample: still returns last sampled value
        clock.set(deadlineNewer.plusSeconds(12).plus(interval.multipliedBy(3)));
        assertThat(gaugeValue()).isEqualTo(12.0);

        // Strictly past 3 intervals without a successful sample (e.g. consecutive failures): NaN
        clock.set(deadlineNewer.plusSeconds(12).plus(interval.multipliedBy(3)).plusMillis(1));
        assertThat(gaugeValue()).isNaN();

        // Clean up newerOrder so it does not affect later tests
        assertThat(stateMachine.transition(OrderTransitionRequest.paymentTimeout(newerOrder.orderId(), "corr-exp2"))
                .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
    }

    private double gaugeValue() {
        return meterRegistry.get(OverduePendingMetrics.METRIC_NAME).gauge().value();
    }
}

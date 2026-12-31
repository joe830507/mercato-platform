package io.github.joe830507.mercato.search.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import io.micrometer.registry.otlp.OtlpConfig;
import io.micrometer.registry.otlp.OtlpMeterRegistry;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** The index delay, and the search histogram as the OTLP registry of the application would build it. */
class SearchMetricsTest extends SearchTestBase {

    @Test
    void delayRunsFromTheEventToTheCommittedWrite() {
        indexClock.now = T0.plusSeconds(3);
        var first = event(product("prd_a", "耳機", sku("黑", 100)));

        publish(first);
        publish(first); // duplicate
        publish(event(product("prd_a", "耳機", sku("黑", 100)))); // same version again
        publish(categoryEvent("cat_a", 2, "音響", false));
        publish(categoryEvent("cat_a", 1, "舊名", false)); // outdated

        assertThat(delay().count()).isEqualTo(2);
        assertThat(delay().totalTime(TimeUnit.SECONDS)).isEqualTo(6);
    }

    @Test
    void failedWritesAndClocksAheadAreNotNegativeDelays() {
        JDBC.sql("ALTER TABLE mercato_search.product_index RENAME TO unavailable").update();
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(
                    () -> publish(event(product("prd_a", "耳機", sku("黑", 100))))).isInstanceOf(RuntimeException.class);
        } finally {
            JDBC.sql("ALTER TABLE mercato_search.unavailable RENAME TO product_index").update();
        }
        assertThat(delay().count()).isZero();

        indexClock.now = T0.minusSeconds(1);
        publish(event(product("prd_a", "耳機", sku("黑", 100))));

        assertThat(delay().count()).isEqualTo(1);
        assertThat(delay().totalTime(TimeUnit.SECONDS)).isZero();
    }

    @Test
    void onlyTheSearchEndpointGetsAHistogram() {
        OtlpMeterRegistry registry = new OtlpMeterRegistry(
                new OtlpConfig() {
                    @Override
                    public String get(String key) {
                        return null;
                    }

                    @Override
                    public boolean enabled() {
                        return false;
                    }
                },
                io.micrometer.core.instrument.Clock.SYSTEM);
        try {
            registry.config().meterFilter(SearchLatencyHistogram.searchLatencyHistogramFilter());

            assertThat(buckets(registry, "/api/v1/search/products"))
                    .contains((double) Duration.ofMillis(300).toNanos())
                    .hasSizeGreaterThan(20);
            assertThat(buckets(registry, "/api/v1/products/{productId}")).isEmpty();
        } finally {
            registry.close();
        }
    }

    private static List<Double> buckets(OtlpMeterRegistry registry, String uri) {
        Timer timer = registry.timer("http.server.requests", "uri", uri);
        timer.record(Duration.ofMillis(20));
        return Arrays.stream(timer.takeSnapshot().histogramCounts()).map(CountAtBucket::bucket).toList();
    }

    private Timer delay() {
        return indexMeters.get(IndexDelayMetrics.DELAY_METRIC_NAME).timer();
    }
}

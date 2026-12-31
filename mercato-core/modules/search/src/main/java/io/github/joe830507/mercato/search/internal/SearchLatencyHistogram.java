package io.github.joe830507.mercato.search.internal;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import java.time.Duration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Adds a histogram to the request timer of the product search, so that its p95 can be computed across
 * instances. Other endpoints keep their count and sum only, which saves a lot of time series.
 */
@Configuration(proxyBeanMethods = false)
class SearchLatencyHistogram {

    @Bean
    static MeterFilter searchLatencyHistogramFilter() {
        return new MeterFilter() {
            @Override
            public DistributionStatisticConfig configure(Meter.Id id, DistributionStatisticConfig config) {
                if (!id.getName().equals("http.server.requests")
                        || !"/api/v1/search/products".equals(id.getTag("uri"))) {
                    return config;
                }
                // Timer boundaries are in nanoseconds. 300 ms is the target of CAT-NFR-003.
                return DistributionStatisticConfig.builder()
                        .percentilesHistogram(true)
                        .serviceLevelObjectives(Duration.ofMillis(300).toNanos())
                        .minimumExpectedValue((double) Duration.ofMillis(1).toNanos())
                        .maximumExpectedValue((double) Duration.ofSeconds(10).toNanos())
                        .build()
                        .merge(config);
            }
        };
    }
}

package io.github.joe830507.mercato.libs.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

class OutboxBacklogMetricsTest {

    private final NamedParameterJdbcTemplate jdbc = mock(NamedParameterJdbcTemplate.class);
    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-27T10:00:00Z"));
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final OutboxProperties properties = new OutboxProperties();
    private OutboxBacklogMetrics metrics;

    @AfterEach
    void stop() {
        metrics.close();
    }

    @Test
    void readsNoDataRatherThanAnOldValue() {
        metrics = create();
        assertThat(pending()).as("before the first sample").isNaN();

        metrics.sample();
        assertThat(pending()).isZero();
        clock.advance(properties.getMetricsSampleInterval().multipliedBy(3));
        assertThat(pending()).isZero();

        doThrow(new DataAccessResourceFailureException("down"))
                .when(jdbc).query(anyString(), any(RowCallbackHandler.class));
        clock.advance(Duration.ofMillis(1));
        assertThat(pending()).isNaN();
    }

    @Test
    void samplesByItselfOnceStartedAndSurvivesFailures() {
        properties.setMetricsSampleInterval(Duration.ofMillis(10));
        doThrow(new DataAccessResourceFailureException("down"))
                .doNothing()
                .when(jdbc).query(anyString(), any(RowCallbackHandler.class));
        metrics = create();

        metrics.start();

        await().untilAsserted(() -> assertThat(pending()).isZero());
        verify(jdbc, org.mockito.Mockito.atLeast(2)).query(anyString(), any(RowCallbackHandler.class));
    }

    @SuppressWarnings("unchecked")
    private OutboxBacklogMetrics create() {
        return new OutboxBacklogMetrics(jdbc, clock, meters, mock(ObjectProvider.class), properties);
    }

    private double pending() {
        return meters.get(OutboxBacklogMetrics.PENDING_METRIC_NAME)
                .tag("topic", EventTopics.CATALOG_EVENTS_V1).gauge().value();
    }
}

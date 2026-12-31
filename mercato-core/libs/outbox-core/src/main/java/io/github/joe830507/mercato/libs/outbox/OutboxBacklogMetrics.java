package io.github.joe830507.mercato.libs.outbox;

import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Backlog of the outbox per topic: how many events are still {@code PENDING} and how long ago the oldest of
 * them was written, including events that wait for a retry or behind a {@code FAILED} one.
 *
 * <p>The database is queried every {@code mercato.outbox.metrics-sample-interval}, never when a gauge is
 * read. A topic without pending events reads 0. Before the first sample, and once samples have failed for
 * three intervals, the gauges read NaN so that an old value does not pass for the current one.
 *
 * <p>Every instance reports the backlog of the whole table: combine them with {@code max}, not {@code sum}.
 */
public class OutboxBacklogMetrics implements AutoCloseable {

    public static final String PENDING_METRIC_NAME = "mercato_outbox_pending_events";
    public static final String OLDEST_PENDING_METRIC_NAME = "mercato_outbox_oldest_pending_seconds";

    private static final int STALE_AFTER_INTERVALS = 3;
    private static final Logger log = LoggerFactory.getLogger(OutboxBacklogMetrics.class);

    private record Backlog(long pending, double oldestSeconds) {
        static final Backlog EMPTY = new Backlog(0, 0);
    }

    private record Sample(Instant takenAt, Map<String, Backlog> topics) {
    }

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final Clock clock;
    private final MeterRegistry meterRegistry;
    private final ObjectProvider<InProcessEventPublisher> publisher;
    private final Duration interval;
    private final String sampleSql;
    private final Set<String> registered = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService executor;
    private volatile Sample latest;

    OutboxBacklogMetrics(
            NamedParameterJdbcTemplate jdbcTemplate,
            Clock clock,
            MeterRegistry meterRegistry,
            ObjectProvider<InProcessEventPublisher> publisher,
            OutboxProperties properties
    ) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.meterRegistry = Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.publisher = Objects.requireNonNull(publisher, "publisher must not be null");
        this.interval = properties.getMetricsSampleInterval();
        this.sampleSql = """
                SELECT topic, count(*) AS pending, min(created_at) AS oldest
                FROM %s.outbox_events
                WHERE status = 'PENDING'
                GROUP BY topic
                """.formatted(properties.getSchema());
        // Its own thread: @Scheduled methods share one, and a slow query there would delay the relay.
        this.executor = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("outbox-backlog-metrics").factory());
        Set.of(EventTopics.CATALOG_EVENTS_V1, EventTopics.ORDER_EVENTS_V1, EventTopics.PAYMENT_EVENTS_V1,
                EventTopics.BEHAVIOR_EVENTS_V1).forEach(this::register);
    }

    /** All consumers have subscribed by now, so their topics are known. */
    @EventListener(ApplicationReadyEvent.class)
    void start() {
        executor.scheduleWithFixedDelay(this::sampleSafely, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** Reads the backlog from the database now. */
    public void sample() {
        Map<String, Backlog> topics = new HashMap<>();
        Instant now = clock.instant();
        jdbcTemplate.query(sampleSql, row -> {
            Instant oldest = row.getObject("oldest", OffsetDateTime.class).toInstant();
            double age = Math.max(0, Duration.between(oldest, now).toMillis() / 1000.0);
            topics.put(row.getString("topic"), new Backlog(row.getLong("pending"), age));
        });
        latest = new Sample(now, Map.copyOf(topics));
        topics.keySet().forEach(this::register);
        InProcessEventPublisher inProcess = publisher.getIfAvailable();
        if (inProcess != null) {
            inProcess.subscribedTopics().forEach(this::register);
        }
    }

    private void sampleSafely() {
        try {
            sample();
        } catch (RuntimeException ex) {
            log.warn("Sampling the outbox backlog failed: error={}", ex.getMessage(), ex);
        }
    }

    private void register(String topic) {
        if (!registered.add(topic)) {
            return;
        }
        Gauge.builder(PENDING_METRIC_NAME, this, metrics -> {
                    Backlog backlog = metrics.current(topic);
                    return backlog == null ? Double.NaN : backlog.pending();
                })
                .description("Outbox events that are still pending")
                .tag("topic", topic)
                .register(meterRegistry);
        Gauge.builder(OLDEST_PENDING_METRIC_NAME, this, metrics -> {
                    Backlog backlog = metrics.current(topic);
                    return backlog == null ? Double.NaN : backlog.oldestSeconds();
                })
                .description("Age of the oldest pending outbox event when last sampled")
                .tag("topic", topic)
                .register(meterRegistry);
        OutboxRelay.failedCounter(meterRegistry, topic);
    }

    private Backlog current(String topic) {
        Sample sample = latest;
        if (sample == null || Duration.between(sample.takenAt(), clock.instant())
                .compareTo(interval.multipliedBy(STALE_AFTER_INTERVALS)) > 0) {
            return null;
        }
        return sample.topics().getOrDefault(topic, Backlog.EMPTY);
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}

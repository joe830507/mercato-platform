package io.github.joe830507.mercato.libs.outbox;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Polling relay worker that claims eligible {@code PENDING} outbox events using
 * {@code FOR UPDATE SKIP LOCKED} with a {@code NOT EXISTS} per-{@code (topic, partition_key)}
 * ordering guard, delivers each event via {@link EventPublisher}, and applies configurable retry
 * backoff and {@code FAILED} alerting (per docs/mercato.md Section 8).
 *
 * <p>If delivery throws a {@link NonRetryableEventException} (directly or in its cause chain),
 * the event transitions straight to {@link OutboxStatus#FAILED} without consuming remaining
 * automatic retries; {@code retry_count} remains unchanged (reflecting only auto-retries already
 * scheduled).
 */
public class OutboxRelay {

    public static final String FAILED_METRIC_NAME = "mercato_outbox_failed_total";
    private static final int MAX_ERROR_LENGTH = 4000;

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private enum PollOutcome {
        NONE,
        PROCESSED,
        TRANSITIONED_TO_FAILED
    }

    private record PollResult(PollOutcome outcome, VirtualMachineError fatalError) {
        static final PollResult NONE = new PollResult(PollOutcome.NONE, null);
        static final PollResult PROCESSED = new PollResult(PollOutcome.PROCESSED, null);
        static final PollResult TRANSITIONED_TO_FAILED = new PollResult(PollOutcome.TRANSITIONED_TO_FAILED, null);
    }

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final TransactionTemplate requiresNewTx;
    private final EventPublisher eventPublisher;
    private final Clock clock;
    private final OutboxProperties properties;
    private final Counter failedCounter;

    private final String claimNextSql;
    private final String markPublishedSql;
    private final String scheduleRetrySql;
    private final String markFailedSql;

    public OutboxRelay(
            NamedParameterJdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            EventPublisher eventPublisher,
            Clock clock,
            MeterRegistry meterRegistry,
            OutboxProperties properties
    ) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        Objects.requireNonNull(transactionManager, "transactionManager must not be null");
        this.requiresNewTx = new TransactionTemplate(transactionManager);
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.eventPublisher = Objects.requireNonNull(eventPublisher, "eventPublisher must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");

        this.failedCounter = Counter.builder(FAILED_METRIC_NAME)
                .description("Total number of outbox events that transitioned to FAILED (exhausted auto-retries or non-retryable failure)")
                .register(meterRegistry);

        String table = properties.getSchema() + ".outbox_events";
        this.claimNextSql = """
                SELECT
                    e.sequence_id,
                    e.event_id,
                    e.aggregate_type,
                    e.aggregate_id,
                    e.partition_key,
                    e.aggregate_version,
                    e.event_type,
                    e.schema_version,
                    e.topic,
                    e.idempotency_key,
                    e.correlation_id,
                    e.causation_id,
                    e.traceparent,
                    e.payload::text AS payload,
                    e.status,
                    e.retry_count,
                    e.next_retry_at,
                    e.last_error,
                    e.occurred_at,
                    e.published_at,
                    e.created_at
                FROM %s e
                WHERE e.status = 'PENDING'
                  AND e.next_retry_at <= :now
                  AND NOT EXISTS (
                      SELECT 1
                      FROM %s earlier
                      WHERE earlier.topic = e.topic
                        AND earlier.partition_key = e.partition_key
                        AND earlier.status IN ('PENDING', 'FAILED')
                        AND earlier.sequence_id < e.sequence_id
                  )
                ORDER BY e.sequence_id ASC
                LIMIT 1
                FOR UPDATE OF e SKIP LOCKED
                """.formatted(table, table);

        this.markPublishedSql = """
                UPDATE %s
                SET status = 'PUBLISHED',
                    published_at = :publishedAt,
                    last_error = NULL
                WHERE event_id = :eventId
                """.formatted(table);

        this.scheduleRetrySql = """
                UPDATE %s
                SET retry_count = :retryCount,
                    next_retry_at = :nextRetryAt,
                    last_error = :lastError
                WHERE event_id = :eventId
                """.formatted(table);

        this.markFailedSql = """
                UPDATE %s
                SET status = 'FAILED',
                    last_error = :lastError
                WHERE event_id = :eventId
                """.formatted(table);
    }

    /**
     * Polls and processes up to {@link OutboxProperties#getBatchSize()} eligible events.
     * Each event is claimed, published, and updated in its own transaction so concurrent relay
     * instances preserve per-{@code partition_key} ordering and crashes roll back only the
     * in-flight event.
     *
     * @return number of events processed (published, scheduled for retry, or transitioned to FAILED)
     */
    public int pollOnce() {
        int processed = 0;
        int maxBatch = properties.getBatchSize();
        for (int i = 0; i < maxBatch; i++) {
            if (!executeSinglePoll()) {
                break;
            }
            processed++;
        }
        return processed;
    }

    /**
     * Claims and processes at most one eligible event in a single transaction.
     *
     * @return {@code true} if an event was claimed and processed, {@code false} if none were eligible
     */
    public boolean pollSingle() {
        return executeSinglePoll();
    }

    private boolean executeSinglePoll() {
        PollResult result = requiresNewTx.execute(status -> pollAndProcessSingle());
        if (result == null) {
            return false;
        }
        if (result.outcome() == PollOutcome.TRANSITIONED_TO_FAILED) {
            failedCounter.increment();
        }
        if (result.fatalError() != null) {
            throw result.fatalError();
        }
        return result.outcome() != PollOutcome.NONE;
    }

    private PollResult pollAndProcessSingle() {
        Instant now = clock.instant();
        MapSqlParameterSource queryParams = new MapSqlParameterSource()
                .addValue("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC));

        List<OutboxEvent> candidates = jdbcTemplate.query(claimNextSql, queryParams, OutboxEventRowMapper.INSTANCE);
        if (candidates.isEmpty()) {
            return PollResult.NONE;
        }

        OutboxEvent event = candidates.getFirst();
        try {
            eventPublisher.publish(event);
        } catch (Throwable ex) {
            // Both top-level and cause-chain non-StackOverflowError VirtualMachineError (e.g., a
            // transient OOM wrapped inside NonRetryableEventException) follow normal retry
            // progression, commit retry/FAILED state, and rethrow the VirtualMachineError
            // post-commit instead of immediately fast-failing and blocking the partition.
            VirtualMachineError vmError = findFatalVirtualMachineError(ex);
            if (vmError != null) {
                PollOutcome failureOutcome = PollOutcome.PROCESSED;
                try {
                    failureOutcome = handlePublishFailure(event, now, vmError);
                } catch (Throwable secondary) {
                    if (secondary != vmError) {
                        vmError.addSuppressed(secondary);
                    }
                    log.error(
                            "Secondary failure while recording VirtualMachineError for outbox event: event_id={}",
                            event.eventId(),
                            secondary
                    );
                }
                log.error(
                        "Fatal VirtualMachineError while publishing outbox event: "
                                + "event_id={}, partition_key={}, aggregate_id={}, event_type={}",
                        event.eventId(),
                        event.partitionKey(),
                        event.aggregateId(),
                        event.eventType(),
                        ex
                );
                return new PollResult(failureOutcome, vmError);
            }
            PollOutcome outcome = handlePublishFailure(event, now, ex);
            return outcome == PollOutcome.TRANSITIONED_TO_FAILED
                    ? PollResult.TRANSITIONED_TO_FAILED
                    : PollResult.PROCESSED;
        }

        // Hook for fault-injection testing (post-publish, pre-commit crash).
        // Intentionally outside the publish try/catch so exceptions roll back this relay transaction.
        beforeMarkPublished(event);

        Instant publishedAt = clock.instant();
        MapSqlParameterSource publishParams = new MapSqlParameterSource()
                .addValue("publishedAt", OffsetDateTime.ofInstant(publishedAt, ZoneOffset.UTC))
                .addValue("eventId", event.eventId());
        jdbcTemplate.update(markPublishedSql, publishParams);
        return PollResult.PROCESSED;
    }

    private PollOutcome handlePublishFailure(OutboxEvent event, Instant now, Throwable ex) {
        // A transient OOM (or other non-StackOverflowError VirtualMachineError) wrapped inside
        // NonRetryableEventException must follow normal retry progression instead of immediately
        // failing and blocking the partition.
        NonRetryableEventException nonRetryable = findFatalVirtualMachineError(ex) != null
                ? null
                : findNonRetryableCause(ex);
        if (nonRetryable != null) {
            String errorMessage = formatError(nonRetryable);
            MapSqlParameterSource params = new MapSqlParameterSource()
                    .addValue("lastError", errorMessage)
                    .addValue("eventId", event.eventId());
            jdbcTemplate.update(markFailedSql, params);
            log.error(
                    "Outbox event transitioned immediately to FAILED (non-retryable): "
                            + "event_id={}, partition_key={}, aggregate_id={}, event_type={}, retry_count={}, non_retryable=true, last_error={}",
                    event.eventId(),
                    event.partitionKey(),
                    event.aggregateId(),
                    event.eventType(),
                    event.retryCount(),
                    errorMessage,
                    ex
            );
            return PollOutcome.TRANSITIONED_TO_FAILED;
        }

        String errorMessage = formatError(ex);
        if (event.retryCount() >= properties.getMaxAutoRetries()) {
            MapSqlParameterSource params = new MapSqlParameterSource()
                    .addValue("lastError", errorMessage)
                    .addValue("eventId", event.eventId());
            jdbcTemplate.update(markFailedSql, params);
            log.error(
                    "Outbox event transitioned to FAILED after exhausting retries: "
                            + "event_id={}, partition_key={}, aggregate_id={}, event_type={}, retry_count={}, last_error={}",
                    event.eventId(),
                    event.partitionKey(),
                    event.aggregateId(),
                    event.eventType(),
                    event.retryCount(),
                    errorMessage,
                    ex
            );
            return PollOutcome.TRANSITIONED_TO_FAILED;
        }

        int nextRetryCount = event.retryCount() + 1;
        Duration backoff = computeBackoff(nextRetryCount);
        Instant nextRetryAt = now.plus(backoff);

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("retryCount", nextRetryCount)
                .addValue("nextRetryAt", OffsetDateTime.ofInstant(nextRetryAt, ZoneOffset.UTC))
                .addValue("lastError", errorMessage)
                .addValue("eventId", event.eventId());
        jdbcTemplate.update(scheduleRetrySql, params);
        log.warn(
                "Outbox event delivery failed; scheduled retry: "
                        + "event_id={}, partition_key={}, aggregate_id={}, event_type={}, retry_count={}, next_retry_at={}, last_error={}",
                event.eventId(),
                event.partitionKey(),
                event.aggregateId(),
                event.eventType(),
                nextRetryCount,
                nextRetryAt,
                errorMessage
        );
        return PollOutcome.PROCESSED;
    }

    Duration computeBackoff(int retryNumber) {
        long initialMs = properties.getInitialBackoff().toMillis();
        long maxMs = properties.getMaxBackoff().toMillis();
        double factor = Math.pow(properties.getBackoffMultiplier(), Math.max(0, retryNumber - 1));
        double computed = initialMs * factor;
        long clampedMs = (computed >= maxMs || Double.isInfinite(computed) || Double.isNaN(computed))
                ? maxMs
                : Math.max(1L, Math.round(computed));
        return Duration.ofMillis(clampedMs);
    }

    /**
     * Extension point invoked immediately after {@link EventPublisher#publish(OutboxEvent)}
     * succeeds and before the outbox row is marked {@code PUBLISHED}. No-op in production;
     * overridable in tests to simulate a crash between publish and DB commit.
     */
    protected void beforeMarkPublished(OutboxEvent event) {
        // No-op in production
    }

    private static VirtualMachineError findFatalVirtualMachineError(Throwable ex) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = ex;
        while (current != null && visited.add(current)) {
            if (current instanceof VirtualMachineError vmError && !(current instanceof StackOverflowError)) {
                return vmError;
            }
            current = current.getCause();
        }
        return null;
    }

    private static NonRetryableEventException findNonRetryableCause(Throwable ex) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable current = ex;
        while (current != null && visited.add(current)) {
            if (current instanceof NonRetryableEventException nonRetryable) {
                return nonRetryable;
            }
            current = current.getCause();
        }
        return null;
    }

    private static String formatError(Throwable ex) {
        String rawMessage = ex.getMessage();
        String sanitizedMessage = rawMessage == null ? null : rawMessage.replace("\u0000", "");
        String className = ex.getClass().getSimpleName().replace("\u0000", "");
        String fullClassName = ex.getClass().getName().replace("\u0000", "");
        String combined = (sanitizedMessage == null || sanitizedMessage.isBlank())
                ? fullClassName
                : className + ": " + sanitizedMessage;
        if (combined.length() > MAX_ERROR_LENGTH) {
            return combined.substring(0, MAX_ERROR_LENGTH);
        }
        return combined;
    }
}

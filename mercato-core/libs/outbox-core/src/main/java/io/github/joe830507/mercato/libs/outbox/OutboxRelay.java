package io.github.joe830507.mercato.libs.outbox;

import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Types;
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
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Polling relay worker that claims eligible {@code ACTIVE} partitions from {@code outbox_partitions}
 * using a 3-phase non-overlapping short-transaction lease protocol:
 * <ol>
 *   <li><b>Tx1a (Claim Lease)</b>: selects one ready {@code ACTIVE} partition via
 *       {@code FOR UPDATE SKIP LOCKED}, counts expired-lease takeovers against
 *       {@code maxAutoRetries} (transitioning to {@code FAILED}/{@code BLOCKED} once exhausted),
 *       writes a unique fencing {@code lease_owner} token and {@code lease_until = now + leaseDuration},
 *       loads the head {@code outbox_events} row, and commits immediately so all DB locks and
 *       connections are released before delivery.</li>
 *   <li><b>Tx2 (Lock-Free Publish)</b>: invokes {@link EventPublisher#publish(OutboxEvent)} while
 *       holding zero {@code outbox_partitions} locks and zero relay DB connections.</li>
 *   <li><b>Tx1b (Fenced Finalize)</b>: re-locks the partition row in a fresh {@code REQUIRES_NEW}
 *       transaction, verifies the fencing token still matches, atomically updates
 *       {@code outbox_events}, and advances/blocks/idles {@code outbox_partitions} using a
 *       non-blocking {@code pg_try_advisory_xact_lock} check before transitioning to {@code IDLE}
 *       so slow writers never block relay threads.</li>
 * </ol>
 *
 * <p>If delivery throws a {@link NonRetryableEventException} (directly or in its cause chain),
 * the event transitions straight to {@link OutboxStatus#FAILED} and the partition transitions to
 * {@code BLOCKED} without consuming remaining automatic retries; {@code retry_count} remains
 * unchanged. A non-{@link StackOverflowError} {@link VirtualMachineError} (top-level or in the
 * cause chain) takes precedence over {@link NonRetryableEventException}, following normal retry
 * progression (6 total attempts) and rethrowing the {@link VirtualMachineError} post-commit.
 *
 * <p>Operational notes:
 * <ul>
 *   <li>Mixed {@code V1}/{@code V2} concurrent writes are <strong>not supported</strong>: stop all
 *       old instances first, apply {@code V2}, then start new instances (zero-downtime migration
 *       would require two-phase Expand-Contract). {@link #reconcileMissingPartitions()} is an
 *       orphan-event safety net (e.g., manual DB fixes or detecting an unstopped old instance),
 *       not rolling-upgrade support.</li>
 *   <li>Transaction isolation: project standard is {@code READ COMMITTED}. Under PostgreSQL
 *       {@code REPEATABLE READ}, a concurrent write does NOT raise {@code 40001}; the transaction
 *       commits successfully and the event may be delayed up to the low-frequency reconcile
 *       interval (~5 minutes).</li>
 * </ul>
 */
public class OutboxRelay {

    public static final String FAILED_METRIC_NAME = "mercato_outbox_failed_total";
    private static final int MAX_ERROR_LENGTH = 4000;
    private static final String LEASE_EXPIRED_RETRY_ERROR = "Lease expired; reclaiming for retry";
    private static final String LEASE_EXPIRED_FAILED_ERROR = "Lease expired after max delivery attempts";
    private static final String TRY_ADVISORY_LOCK_SQL =
            "SELECT pg_try_advisory_xact_lock(hashtextextended(:lockKey, 0))";

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private enum PollOutcome {
        NONE,
        PROCESSED,
        TRANSITIONED_TO_FAILED,
        FENCED,
        RECHECKED
    }

    private enum ClaimAction {
        NONE,
        CLAIMED,
        RECHECKED,
        FAILED_ON_LEASE_EXPIRY
    }

    private record PartitionCandidate(String topic, String partitionKey, long headSequenceId, Instant leaseUntil) {
    }

    private record ClaimedEvent(OutboxEvent event, String workerToken) {
    }

    private record ClaimResult(ClaimAction action, ClaimedEvent claimed, OutboxEvent failedEvent) {
        static final ClaimResult NONE = new ClaimResult(ClaimAction.NONE, null, null);
        static final ClaimResult RECHECKED = new ClaimResult(ClaimAction.RECHECKED, null, null);

        static ClaimResult claimed(OutboxEvent event, String workerToken) {
            return new ClaimResult(ClaimAction.CLAIMED, new ClaimedEvent(event, workerToken), null);
        }

        static ClaimResult failedOnLeaseExpiry(OutboxEvent event) {
            return new ClaimResult(ClaimAction.FAILED_ON_LEASE_EXPIRY, null, event);
        }
    }

    private record PartitionLockState(Long headSequenceId, String status, String leaseOwner) {
    }

    private record NextEventRow(long sequenceId, OutboxStatus status, Instant nextRetryAt) {
    }

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final TransactionTemplate requiresNewTx;
    private final EventPublisher eventPublisher;
    private final Clock clock;
    private final OutboxProperties properties;
    private final MeterRegistry meterRegistry;

    private final String claimPartitionSql;
    private final String acquireLeaseSql;
    private final String loadEventBySeqSql;
    private final String incrementLeaseRetrySql;
    private final String lockPartitionSql;
    private final String markPublishedSql;
    private final String scheduleRetrySql;
    private final String markFailedSql;
    private final String findNextAfterSeqSql;
    private final String findEarliestActiveSql;
    private final String updatePartitionActiveSql;
    private final String updatePartitionBlockedSql;
    private final String updatePartitionIdleSql;
    private final String updatePartitionRetrySql;
    private final String reconcileMissingPartitionsSql;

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
        this.meterRegistry = Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");

        // Present at 0 from the start, so that increase() sees the first failure of a topic.
        List.of(EventTopics.CATALOG_EVENTS_V1, EventTopics.ORDER_EVENTS_V1, EventTopics.PAYMENT_EVENTS_V1,
                        EventTopics.PAYMENT_COMMANDS_V1, EventTopics.BEHAVIOR_EVENTS_V1)
                .forEach(topic -> failedCounter(meterRegistry, topic));

        String eventsTable = properties.getSchema() + ".outbox_events";
        String partitionsTable = properties.getSchema() + ".outbox_partitions";

        this.claimPartitionSql = """
                SELECT topic, partition_key, head_sequence_id, lease_until
                FROM %s
                WHERE status = 'ACTIVE'
                  AND next_retry_at <= :now
                  AND (lease_until IS NULL OR lease_until <= :now)
                ORDER BY head_sequence_id ASC
                LIMIT 1
                FOR UPDATE SKIP LOCKED
                """.formatted(partitionsTable);

        this.acquireLeaseSql = """
                UPDATE %s
                SET lease_until = :leaseUntil,
                    lease_owner = :leaseOwner,
                    updated_at = :updatedAt
                WHERE topic = :topic
                  AND partition_key = :partitionKey
                """.formatted(partitionsTable);

        this.loadEventBySeqSql = """
                SELECT
                    sequence_id,
                    event_id,
                    aggregate_type,
                    aggregate_id,
                    partition_key,
                    aggregate_version,
                    event_type,
                    schema_version,
                    topic,
                    idempotency_key,
                    correlation_id,
                    causation_id,
                    traceparent,
                    payload::text AS payload,
                    status,
                    retry_count,
                    next_retry_at,
                    last_error,
                    occurred_at,
                    published_at,
                    created_at
                FROM %s
                WHERE sequence_id = :sequenceId
                """.formatted(eventsTable);

        this.incrementLeaseRetrySql = """
                UPDATE %s
                SET retry_count = :retryCount,
                    last_error = :lastError
                WHERE event_id = :eventId
                """.formatted(eventsTable);

        this.lockPartitionSql = """
                SELECT head_sequence_id, status, lease_owner
                FROM %s
                WHERE topic = :topic
                  AND partition_key = :partitionKey
                FOR UPDATE
                """.formatted(partitionsTable);

        this.markPublishedSql = """
                UPDATE %s
                SET status = 'PUBLISHED',
                    published_at = :publishedAt,
                    last_error = NULL
                WHERE event_id = :eventId
                """.formatted(eventsTable);

        this.scheduleRetrySql = """
                UPDATE %s
                SET retry_count = :retryCount,
                    next_retry_at = :nextRetryAt,
                    last_error = :lastError
                WHERE event_id = :eventId
                """.formatted(eventsTable);

        this.markFailedSql = """
                UPDATE %s
                SET status = 'FAILED',
                    last_error = :lastError
                WHERE event_id = :eventId
                """.formatted(eventsTable);

        this.findNextAfterSeqSql = """
                SELECT sequence_id, status, next_retry_at
                FROM %s
                WHERE topic = :topic
                  AND partition_key = :partitionKey
                  AND sequence_id > :sequenceId
                  AND status IN ('PENDING', 'FAILED')
                ORDER BY sequence_id ASC
                LIMIT 1
                """.formatted(eventsTable);

        this.findEarliestActiveSql = """
                SELECT sequence_id, status, next_retry_at
                FROM %s
                WHERE topic = :topic
                  AND partition_key = :partitionKey
                  AND status IN ('PENDING', 'FAILED')
                ORDER BY sequence_id ASC
                LIMIT 1
                """.formatted(eventsTable);

        this.updatePartitionActiveSql = """
                UPDATE %s
                SET status = 'ACTIVE',
                    head_sequence_id = :headSequenceId,
                    next_retry_at = :nextRetryAt,
                    lease_until = NULL,
                    lease_owner = NULL,
                    updated_at = :updatedAt
                WHERE topic = :topic
                  AND partition_key = :partitionKey
                """.formatted(partitionsTable);

        this.updatePartitionBlockedSql = """
                UPDATE %s
                SET status = 'BLOCKED',
                    head_sequence_id = :headSequenceId,
                    next_retry_at = :nextRetryAt,
                    lease_until = NULL,
                    lease_owner = NULL,
                    updated_at = :updatedAt
                WHERE topic = :topic
                  AND partition_key = :partitionKey
                """.formatted(partitionsTable);

        this.updatePartitionIdleSql = """
                UPDATE %s
                SET status = 'IDLE',
                    head_sequence_id = NULL,
                    next_retry_at = NULL,
                    lease_until = NULL,
                    lease_owner = NULL,
                    updated_at = :updatedAt
                WHERE topic = :topic
                  AND partition_key = :partitionKey
                """.formatted(partitionsTable);

        this.updatePartitionRetrySql = """
                UPDATE %s
                SET next_retry_at = :nextRetryAt,
                    lease_until = NULL,
                    lease_owner = NULL,
                    updated_at = :updatedAt
                WHERE topic = :topic
                  AND partition_key = :partitionKey
                """.formatted(partitionsTable);

        this.reconcileMissingPartitionsSql = """
                INSERT INTO %s (
                    topic,
                    partition_key,
                    head_sequence_id,
                    status,
                    next_retry_at,
                    lease_until,
                    lease_owner,
                    updated_at
                )
                SELECT
                    topic,
                    partition_key,
                    head_sequence_id,
                    status,
                    next_retry_at,
                    NULL,
                    NULL,
                    :updatedAt
                FROM (
                    SELECT DISTINCT ON (e.topic, e.partition_key)
                        e.topic,
                        e.partition_key,
                        e.sequence_id AS head_sequence_id,
                        CASE WHEN e.status = 'FAILED' THEN 'BLOCKED' ELSE 'ACTIVE' END AS status,
                        CASE WHEN e.status = 'FAILED' THEN NULL ELSE e.next_retry_at END AS next_retry_at
                    FROM %s e
                    LEFT JOIN %s p
                      ON p.topic = e.topic
                     AND p.partition_key = e.partition_key
                    WHERE e.status IN ('PENDING', 'FAILED')
                      AND (p.topic IS NULL OR p.status = 'IDLE')
                    ORDER BY e.topic, e.partition_key, e.sequence_id ASC
                ) orphans
                ORDER BY topic, partition_key
                ON CONFLICT (topic, partition_key) DO UPDATE
                SET head_sequence_id = EXCLUDED.head_sequence_id,
                    status = EXCLUDED.status,
                    next_retry_at = EXCLUDED.next_retry_at,
                    lease_until = NULL,
                    lease_owner = NULL,
                    updated_at = EXCLUDED.updated_at
                WHERE %s.status = 'IDLE'
                """.formatted(partitionsTable, eventsTable, partitionsTable, partitionsTable);
    }

    /**
     * Polls and processes up to {@link OutboxProperties#getBatchSize()} eligible events.
     * Each event is claimed in Tx1a, delivered lock-free in Tx2, and finalized with lease fencing
     * in Tx1b.
     *
     * @return number of events processed (published, scheduled for retry, or transitioned to FAILED)
     */
    public int pollOnce() {
        int processed = 0;
        int maxBatch = properties.getBatchSize();
        int maxIterations = maxBatch * 2;
        for (int i = 0; i < maxIterations && processed < maxBatch; i++) {
            PollOutcome outcome = executeSinglePoll();
            if (outcome == PollOutcome.NONE) {
                break;
            }
            if (outcome == PollOutcome.PROCESSED || outcome == PollOutcome.TRANSITIONED_TO_FAILED) {
                processed++;
            }
        }
        return processed;
    }

    /**
     * Claims and processes at most one eligible event.
     *
     * @return {@code true} if an event was claimed and finalized (not fenced/rechecked), {@code false} otherwise
     */
    public boolean pollSingle() {
        PollOutcome outcome = executeSinglePoll();
        return outcome == PollOutcome.PROCESSED || outcome == PollOutcome.TRANSITIONED_TO_FAILED;
    }

    /**
     * Orphan-event safety net: idempotently reconciles any {@code PENDING} or {@code FAILED}
     * events in {@code outbox_events} whose {@code outbox_partitions} row is missing or
     * {@code IDLE} (for example after manual DB fixes or to detect an unstopped {@code V1}
     * instance). Not intended for rolling {@code V1 -> V2} upgrades (mixed concurrent writes are
     * unsupported; stop all old instances first, apply {@code V2}, then start new instances).
     * Kept completely off the hot {@code Tx1a} claim path.
     *
     * @return number of partitions inserted or woken from {@code IDLE}
     */
    public int reconcileMissingPartitions() {
        Integer count = requiresNewTx.execute(status -> {
            OffsetDateTime nowUtc = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
            return jdbcTemplate.update(
                    reconcileMissingPartitionsSql,
                    new MapSqlParameterSource("updatedAt", nowUtc)
            );
        });
        int reconciled = count != null ? count : 0;
        if (reconciled > 0) {
            log.warn(
                    "Outbox orphan-event safety net reconciled missing/IDLE partitions: "
                            + "reconciled_count={} (investigate manual DB edits or unstopped V1 instances)",
                    reconciled
            );
        }
        return reconciled;
    }

    /** Registers on first use; later calls return the same counter. */
    static Counter failedCounter(MeterRegistry registry, String topic) {
        return Counter.builder(FAILED_METRIC_NAME)
                .description("Total number of outbox events that transitioned to FAILED (exhausted auto-retries or non-retryable failure)")
                .tag("topic", topic)
                .register(registry);
    }

    private PollOutcome executeSinglePoll() {
        // Phase 1 (Tx1a): Claim partition lease and commit immediately (< 1ms).
        ClaimResult claimResult = requiresNewTx.execute(status -> claimNextEvent());
        if (claimResult == null || claimResult.action() == ClaimAction.NONE) {
            return PollOutcome.NONE;
        }
        if (claimResult.action() == ClaimAction.RECHECKED) {
            return PollOutcome.RECHECKED;
        }
        if (claimResult.action() == ClaimAction.FAILED_ON_LEASE_EXPIRY) {
            OutboxEvent failedEvent = claimResult.failedEvent();
            failedCounter(meterRegistry, failedEvent.topic()).increment();
            log.error(
                    "Outbox event transitioned to FAILED after expired lease exceeded max delivery attempts: "
                            + "event_id={}, correlation_id={}, traceparent={}, partition_key={}, aggregate_id={}, event_type={}, retry_count={}, last_error={}",
                    failedEvent.eventId(),
                    failedEvent.correlationId(),
                    failedEvent.traceparent(),
                    failedEvent.partitionKey(),
                    failedEvent.aggregateId(),
                    failedEvent.eventType(),
                    failedEvent.retryCount(),
                    LEASE_EXPIRED_FAILED_ERROR
            );
            return PollOutcome.TRANSITIONED_TO_FAILED;
        }

        ClaimedEvent claimed = claimResult.claimed();

        // Phase 2 (Tx2): Lock-free publish & consumer execution.
        Throwable publishError = null;
        VirtualMachineError fatalError = null;
        try {
            eventPublisher.publish(claimed.event());
        } catch (Throwable ex) {
            publishError = ex;
            // Both top-level and cause-chain non-StackOverflowError VirtualMachineError (e.g., a
            // transient OOM wrapped inside NonRetryableEventException) follow normal retry
            // progression, commit retry/FAILED state in Tx1b, and rethrow the VirtualMachineError
            // post-commit instead of immediately fast-failing and blocking the partition.
            fatalError = findFatalVirtualMachineError(ex);
        }

        if (publishError == null) {
            // Hook for fault-injection testing (post-publish, pre-commit crash).
            // Intentionally outside publish try/catch and before Tx1b so exceptions simulate
            // a worker crash after publish and before finalizing PUBLISHED in Tx1b.
            beforeMarkPublished(claimed.event());
        }

        // Phase 3 (Tx1b): Fenced finalize in a fresh short REQUIRES_NEW transaction.
        if (fatalError != null) {
            PollOutcome outcome = PollOutcome.PROCESSED;
            final Throwable errorToRecord = fatalError;
            try {
                PollOutcome tx1bOutcome = requiresNewTx.execute(
                        status -> finalizeEvent(claimed, errorToRecord)
                );
                if (tx1bOutcome != null) {
                    outcome = tx1bOutcome;
                }
            } catch (Throwable secondary) {
                if (secondary != fatalError) {
                    fatalError.addSuppressed(secondary);
                }
                log.error(
                        "Secondary failure while recording VirtualMachineError for outbox event: event_id={}, correlation_id={}, traceparent={}",
                        claimed.event().eventId(),
                        claimed.event().correlationId(),
                        claimed.event().traceparent(),
                        secondary
                );
            }
            if (outcome == PollOutcome.TRANSITIONED_TO_FAILED) {
                failedCounter(meterRegistry, claimed.event().topic()).increment();
            }
            log.error(
                    "Fatal VirtualMachineError while publishing outbox event: "
                            + "event_id={}, correlation_id={}, traceparent={}, partition_key={}, aggregate_id={}, event_type={}",
                    claimed.event().eventId(),
                    claimed.event().correlationId(),
                    claimed.event().traceparent(),
                    claimed.event().partitionKey(),
                    claimed.event().aggregateId(),
                    claimed.event().eventType(),
                    publishError
            );
            throw fatalError;
        }

        final Throwable nonFatalError = publishError;
        PollOutcome outcome = requiresNewTx.execute(
                status -> finalizeEvent(claimed, nonFatalError)
        );
        if (outcome == null) {
            return PollOutcome.NONE;
        }
        if (outcome == PollOutcome.TRANSITIONED_TO_FAILED) {
            failedCounter(meterRegistry, claimed.event().topic()).increment();
        }
        return outcome;
    }

    private ClaimResult claimNextEvent() {
        Instant now = clock.instant();
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

        List<PartitionCandidate> candidates = jdbcTemplate.query(
                claimPartitionSql,
                new MapSqlParameterSource("now", nowUtc),
                (rs, rowNum) -> {
                    OffsetDateTime leaseUntilOdt = rs.getObject("lease_until", OffsetDateTime.class);
                    return new PartitionCandidate(
                            rs.getString("topic"),
                            rs.getString("partition_key"),
                            rs.getLong("head_sequence_id"),
                            leaseUntilOdt != null ? leaseUntilOdt.toInstant() : null
                    );
                }
        );
        if (candidates.isEmpty()) {
            return ClaimResult.NONE;
        }

        PartitionCandidate candidate = candidates.getFirst();
        List<OutboxEvent> events = jdbcTemplate.query(
                loadEventBySeqSql,
                new MapSqlParameterSource("sequenceId", candidate.headSequenceId()),
                OutboxEventRowMapper.INSTANCE
        );

        if (events.isEmpty()) {
            recomputePartitionHead(candidate.topic(), candidate.partitionKey(), nowUtc);
            return ClaimResult.RECHECKED;
        }

        OutboxEvent event = events.getFirst();
        if (event.status() == OutboxStatus.PUBLISHED) {
            // Deferred IDLE recheck (D3) or already-published head: do NOT increment retry_count.
            advanceOrDeferIdle(candidate.topic(), candidate.partitionKey(), event.sequenceId(), now, nowUtc);
            return ClaimResult.RECHECKED;
        }
        if (event.status() != OutboxStatus.PENDING) {
            // Anomalous state self-heal (e.g., head is already FAILED while partition was ACTIVE).
            recomputePartitionHead(candidate.topic(), candidate.partitionKey(), nowUtc);
            return ClaimResult.RECHECKED;
        }

        boolean expiredLeaseTakeover = candidate.leaseUntil() != null;
        if (expiredLeaseTakeover) {
            int nextRetryCount = event.retryCount() + 1;
            if (nextRetryCount > properties.getMaxAutoRetries()) {
                jdbcTemplate.update(
                        markFailedSql,
                        new MapSqlParameterSource()
                                .addValue("lastError", LEASE_EXPIRED_FAILED_ERROR)
                                .addValue("eventId", event.eventId())
                );
                jdbcTemplate.update(
                        updatePartitionBlockedSql,
                        new MapSqlParameterSource()
                                .addValue("headSequenceId", event.sequenceId())
                                .addValue("nextRetryAt", null, Types.TIMESTAMP_WITH_TIMEZONE)
                                .addValue("updatedAt", nowUtc)
                                .addValue("topic", candidate.topic())
                                .addValue("partitionKey", candidate.partitionKey())
                );
                return ClaimResult.failedOnLeaseExpiry(event);
            }

            jdbcTemplate.update(
                    incrementLeaseRetrySql,
                    new MapSqlParameterSource()
                            .addValue("retryCount", nextRetryCount)
                            .addValue("lastError", LEASE_EXPIRED_RETRY_ERROR)
                            .addValue("eventId", event.eventId())
            );
            event = withRetryCountAndError(event, nextRetryCount, LEASE_EXPIRED_RETRY_ERROR);
            log.warn(
                    "Outbox lease expired; reclaiming for retry: "
                            + "event_id={}, correlation_id={}, traceparent={}, partition_key={}, aggregate_id={}, event_type={}, retry_count={}",
                    event.eventId(),
                    event.correlationId(),
                    event.traceparent(),
                    event.partitionKey(),
                    event.aggregateId(),
                    event.eventType(),
                    nextRetryCount
            );
        }

        String workerToken = UUID.randomUUID().toString();
        OffsetDateTime leaseUntilUtc = OffsetDateTime.ofInstant(
                now.plus(properties.getLeaseDuration()),
                ZoneOffset.UTC
        );

        MapSqlParameterSource leaseParams = new MapSqlParameterSource()
                .addValue("leaseUntil", leaseUntilUtc)
                .addValue("leaseOwner", workerToken)
                .addValue("updatedAt", nowUtc)
                .addValue("topic", candidate.topic())
                .addValue("partitionKey", candidate.partitionKey());
        jdbcTemplate.update(acquireLeaseSql, leaseParams);

        return ClaimResult.claimed(event, workerToken);
    }

    private PollOutcome finalizeEvent(ClaimedEvent claimed, Throwable publishError) {
        OutboxEvent event = claimed.event();
        String topic = event.topic();
        String partitionKey = event.partitionKey();

        MapSqlParameterSource partitionKeyParams = new MapSqlParameterSource()
                .addValue("topic", topic)
                .addValue("partitionKey", partitionKey);

        List<PartitionLockState> lockStates = jdbcTemplate.query(
                lockPartitionSql,
                partitionKeyParams,
                (rs, rowNum) -> new PartitionLockState(
                        rs.getObject("head_sequence_id", Long.class),
                        rs.getString("status"),
                        rs.getString("lease_owner")
                )
        );

        if (lockStates.isEmpty()) {
            log.warn(
                    "Outbox lease fencing rejected finalize (partition row missing): "
                            + "event_id={}, topic={}, partition_key={}, expected_owner={}",
                    event.eventId(),
                    topic,
                    partitionKey,
                    claimed.workerToken()
            );
            return PollOutcome.FENCED;
        }

        PartitionLockState current = lockStates.getFirst();
        boolean fencedValid = Objects.equals(current.leaseOwner(), claimed.workerToken())
                && Objects.equals(current.headSequenceId(), event.sequenceId())
                && "ACTIVE".equals(current.status());
        if (!fencedValid) {
            log.warn(
                    "Outbox lease fencing rejected stale finalize: "
                            + "event_id={}, topic={}, partition_key={}, expected_owner={}, actual_owner={}, actual_status={}, actual_head={}",
                    event.eventId(),
                    topic,
                    partitionKey,
                    claimed.workerToken(),
                    current.leaseOwner(),
                    current.status(),
                    current.headSequenceId()
            );
            return PollOutcome.FENCED;
        }

        Instant now = clock.instant();
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

        if (publishError == null) {
            MapSqlParameterSource publishParams = new MapSqlParameterSource()
                    .addValue("publishedAt", nowUtc)
                    .addValue("eventId", event.eventId());
            jdbcTemplate.update(markPublishedSql, publishParams);

            advanceOrDeferIdle(topic, partitionKey, event.sequenceId(), now, nowUtc);
            return PollOutcome.PROCESSED;
        }

        return handlePublishFailure(event, now, nowUtc, publishError);
    }

    /**
     * Advances {@code outbox_partitions} past {@code publishedSequenceId} without ever blocking on
     * an uncommitted writer:
     * <ol>
     *   <li>If a committed {@code PENDING}/{@code FAILED} row with {@code sequence_id > cur} exists,
     *       advance immediately without touching any advisory lock.</li>
     *   <li>Otherwise, attempt non-blocking {@code pg_try_advisory_xact_lock}:
     *     <ul>
     *       <li>If acquired: re-query once (advancing if a writer committed just before the lock,
     *           else transitioning cleanly to {@code IDLE}).</li>
     *       <li>If not acquired (an uncommitted writer holds the advisory lock): leave the event
     *           {@code PUBLISHED}, keep the partition {@code ACTIVE} at {@code head_sequence_id = cur},
     *           clear lease, and schedule a non-blocking recheck at {@code now + idleRecheckDelay}.</li>
     *     </ul>
     *   </li>
     * </ol>
     */
    private void advanceOrDeferIdle(
            String topic,
            String partitionKey,
            long publishedSequenceId,
            Instant now,
            OffsetDateTime nowUtc
    ) {
        List<NextEventRow> nextRows = findNextAfterSequence(topic, partitionKey, publishedSequenceId);
        if (!nextRows.isEmpty()) {
            applyNextPartitionHead(topic, partitionKey, nextRows, nowUtc);
            return;
        }

        String lockKey = OutboxWriter.advisoryLockKey(topic, partitionKey);
        Boolean lockAcquired = jdbcTemplate.queryForObject(
                TRY_ADVISORY_LOCK_SQL,
                new MapSqlParameterSource("lockKey", lockKey),
                Boolean.class
        );
        if (Boolean.TRUE.equals(lockAcquired)) {
            List<NextEventRow> recheckedRows = findNextAfterSequence(topic, partitionKey, publishedSequenceId);
            applyNextPartitionHead(topic, partitionKey, recheckedRows, nowUtc);
            return;
        }

        // Slow writer currently holds the per-(topic, partition_key) advisory lock: never block!
        // Keep partition ACTIVE at publishedSequenceId, clear lease, and defer IDLE recheck.
        OffsetDateTime recheckAtUtc = OffsetDateTime.ofInstant(
                now.plus(properties.getIdleRecheckDelay()),
                ZoneOffset.UTC
        );
        jdbcTemplate.update(
                updatePartitionRetrySql,
                new MapSqlParameterSource()
                        .addValue("nextRetryAt", recheckAtUtc)
                        .addValue("updatedAt", nowUtc)
                        .addValue("topic", topic)
                        .addValue("partitionKey", partitionKey)
        );
    }

    private List<NextEventRow> findNextAfterSequence(String topic, String partitionKey, long publishedSequenceId) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("topic", topic)
                .addValue("partitionKey", partitionKey)
                .addValue("sequenceId", publishedSequenceId);
        return jdbcTemplate.query(
                findNextAfterSeqSql,
                params,
                (rs, rowNum) -> new NextEventRow(
                        rs.getLong("sequence_id"),
                        OutboxStatus.valueOf(rs.getString("status")),
                        rs.getObject("next_retry_at", OffsetDateTime.class).toInstant()
                )
        );
    }

    private void recomputePartitionHead(String topic, String partitionKey, OffsetDateTime nowUtc) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("topic", topic)
                .addValue("partitionKey", partitionKey);

        List<NextEventRow> nextRows = jdbcTemplate.query(
                findEarliestActiveSql,
                params,
                (rs, rowNum) -> new NextEventRow(
                        rs.getLong("sequence_id"),
                        OutboxStatus.valueOf(rs.getString("status")),
                        rs.getObject("next_retry_at", OffsetDateTime.class).toInstant()
                )
        );
        applyNextPartitionHead(topic, partitionKey, nextRows, nowUtc);
    }

    private void applyNextPartitionHead(
            String topic,
            String partitionKey,
            List<NextEventRow> nextRows,
            OffsetDateTime nowUtc
    ) {
        if (nextRows.isEmpty()) {
            jdbcTemplate.update(
                    updatePartitionIdleSql,
                    new MapSqlParameterSource()
                            .addValue("updatedAt", nowUtc)
                            .addValue("topic", topic)
                            .addValue("partitionKey", partitionKey)
            );
            return;
        }

        NextEventRow next = nextRows.getFirst();
        if (next.status() == OutboxStatus.PENDING) {
            jdbcTemplate.update(
                    updatePartitionActiveSql,
                    new MapSqlParameterSource()
                            .addValue("headSequenceId", next.sequenceId())
                            .addValue("nextRetryAt", OffsetDateTime.ofInstant(next.nextRetryAt(), ZoneOffset.UTC))
                            .addValue("updatedAt", nowUtc)
                            .addValue("topic", topic)
                            .addValue("partitionKey", partitionKey)
            );
        } else {
            jdbcTemplate.update(
                    updatePartitionBlockedSql,
                    new MapSqlParameterSource()
                            .addValue("headSequenceId", next.sequenceId())
                            .addValue("nextRetryAt", OffsetDateTime.ofInstant(next.nextRetryAt(), ZoneOffset.UTC))
                            .addValue("updatedAt", nowUtc)
                            .addValue("topic", topic)
                            .addValue("partitionKey", partitionKey)
            );
        }
    }

    private PollOutcome handlePublishFailure(OutboxEvent event, Instant now, OffsetDateTime nowUtc, Throwable ex) {
        // A transient OOM (or other non-StackOverflowError VirtualMachineError) wrapped inside
        // NonRetryableEventException must follow normal retry progression instead of immediately
        // failing and blocking the partition.
        NonRetryableEventException nonRetryable = findFatalVirtualMachineError(ex) != null
                ? null
                : findNonRetryableCause(ex);
        if (nonRetryable != null) {
            String errorMessage = formatError(nonRetryable);
            jdbcTemplate.update(
                    markFailedSql,
                    new MapSqlParameterSource()
                            .addValue("lastError", errorMessage)
                            .addValue("eventId", event.eventId())
            );
            jdbcTemplate.update(
                    updatePartitionBlockedSql,
                    new MapSqlParameterSource()
                            .addValue("headSequenceId", event.sequenceId())
                            .addValue("nextRetryAt", null, Types.TIMESTAMP_WITH_TIMEZONE)
                            .addValue("updatedAt", nowUtc)
                            .addValue("topic", event.topic())
                            .addValue("partitionKey", event.partitionKey())
            );
            log.error(
                    "Outbox event transitioned immediately to FAILED (non-retryable): "
                            + "event_id={}, correlation_id={}, traceparent={}, partition_key={}, aggregate_id={}, event_type={}, retry_count={}, non_retryable=true, last_error={}",
                    event.eventId(),
                    event.correlationId(),
                    event.traceparent(),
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
            jdbcTemplate.update(
                    markFailedSql,
                    new MapSqlParameterSource()
                            .addValue("lastError", errorMessage)
                            .addValue("eventId", event.eventId())
            );
            jdbcTemplate.update(
                    updatePartitionBlockedSql,
                    new MapSqlParameterSource()
                            .addValue("headSequenceId", event.sequenceId())
                            .addValue("nextRetryAt", null, Types.TIMESTAMP_WITH_TIMEZONE)
                            .addValue("updatedAt", nowUtc)
                            .addValue("topic", event.topic())
                            .addValue("partitionKey", event.partitionKey())
            );
            log.error(
                    "Outbox event transitioned to FAILED after exhausting retries: "
                            + "event_id={}, correlation_id={}, traceparent={}, partition_key={}, aggregate_id={}, event_type={}, retry_count={}, last_error={}",
                    event.eventId(),
                    event.correlationId(),
                    event.traceparent(),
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
        OffsetDateTime nextRetryAtUtc = OffsetDateTime.ofInstant(nextRetryAt, ZoneOffset.UTC);

        jdbcTemplate.update(
                scheduleRetrySql,
                new MapSqlParameterSource()
                        .addValue("retryCount", nextRetryCount)
                        .addValue("nextRetryAt", nextRetryAtUtc)
                        .addValue("lastError", errorMessage)
                        .addValue("eventId", event.eventId())
        );
        jdbcTemplate.update(
                updatePartitionRetrySql,
                new MapSqlParameterSource()
                        .addValue("nextRetryAt", nextRetryAtUtc)
                        .addValue("updatedAt", nowUtc)
                        .addValue("topic", event.topic())
                        .addValue("partitionKey", event.partitionKey())
        );
        log.warn(
                "Outbox event delivery failed; scheduled retry: "
                        + "event_id={}, correlation_id={}, traceparent={}, partition_key={}, aggregate_id={}, event_type={}, retry_count={}, next_retry_at={}, last_error={}",
                event.eventId(),
                event.correlationId(),
                event.traceparent(),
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
     * succeeds and before Tx1b marks the outbox row {@code PUBLISHED}. No-op in production;
     * overridable in tests to simulate a crash between publish and Tx1b commit.
     */
    protected void beforeMarkPublished(OutboxEvent event) {
        // No-op in production
    }

    private static OutboxEvent withRetryCountAndError(OutboxEvent event, int retryCount, String lastError) {
        return new OutboxEvent(
                event.sequenceId(),
                event.eventId(),
                event.aggregateType(),
                event.aggregateId(),
                event.partitionKey(),
                event.aggregateVersion(),
                event.eventType(),
                event.schemaVersion(),
                event.topic(),
                event.idempotencyKey(),
                event.correlationId(),
                event.causationId(),
                event.traceparent(),
                event.payload(),
                event.status(),
                retryCount,
                event.nextRetryAt(),
                lastError,
                event.occurredAt(),
                event.publishedAt(),
                event.createdAt()
        );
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

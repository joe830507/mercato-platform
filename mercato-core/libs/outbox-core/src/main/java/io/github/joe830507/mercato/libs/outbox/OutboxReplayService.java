package io.github.joe830507.mercato.libs.outbox;

import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Internal operational service for manually replaying {@link OutboxStatus#FAILED} outbox events
 * (per docs/mercato.md Section 8).
 *
 * <p>External Admin HTTP exposure ({@code POST /api/admin/outbox/{eventId}/replay}) is deferred
 * to P0a Item 4 (Auth &amp; Audit) and will delegate to this service.
 */
public class OutboxReplayService {

    private static final Logger log = LoggerFactory.getLogger(OutboxReplayService.class);

    private record EventPartitionRef(String topic, String partitionKey) {
    }

    private record EarliestEventRow(long sequenceId, OutboxStatus status, Instant nextRetryAt) {
    }

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final String lookupPartitionRefSql;
    private final String lockPartitionSql;
    private final String selectForUpdateSql;
    private final String resetToPendingSql;
    private final String findEarliestActiveSql;
    private final String upsertPartitionHeadSql;

    public OutboxReplayService(
            NamedParameterJdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            Clock clock,
            OutboxProperties properties
    ) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        Objects.requireNonNull(transactionManager, "transactionManager must not be null");
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        Objects.requireNonNull(properties, "properties must not be null");

        String eventsTable = properties.getSchema() + ".outbox_events";
        String partitionsTable = properties.getSchema() + ".outbox_partitions";

        this.lookupPartitionRefSql = """
                SELECT topic, partition_key
                FROM %s
                WHERE event_id = :eventId
                """.formatted(eventsTable);

        this.lockPartitionSql = """
                SELECT status
                FROM %s
                WHERE topic = :topic
                  AND partition_key = :partitionKey
                FOR UPDATE
                """.formatted(partitionsTable);

        this.selectForUpdateSql = """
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
                WHERE event_id = :eventId
                FOR UPDATE
                """.formatted(eventsTable);

        this.resetToPendingSql = """
                UPDATE %s
                SET status = 'PENDING',
                    retry_count = 0,
                    next_retry_at = :nextRetryAt,
                    last_error = NULL
                WHERE event_id = :eventId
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

        this.upsertPartitionHeadSql = """
                INSERT INTO %s (
                    topic,
                    partition_key,
                    head_sequence_id,
                    status,
                    next_retry_at,
                    lease_until,
                    lease_owner,
                    updated_at
                ) VALUES (
                    :topic,
                    :partitionKey,
                    :headSequenceId,
                    :status,
                    :nextRetryAt,
                    NULL,
                    NULL,
                    :updatedAt
                )
                ON CONFLICT (topic, partition_key) DO UPDATE
                SET head_sequence_id = EXCLUDED.head_sequence_id,
                    status = EXCLUDED.status,
                    next_retry_at = EXCLUDED.next_retry_at,
                    lease_until = NULL,
                    lease_owner = NULL,
                    updated_at = EXCLUDED.updated_at
                """.formatted(partitionsTable);
    }

    public OutboxEvent replay(UUID eventId) {
        return replay(eventId, null, null);
    }

    /**
     * Resets a {@code FAILED} outbox event back to {@code PENDING} with {@code retry_count = 0}
     * and {@code next_retry_at = clock.instant()}, then recomputes the {@code outbox_partitions}
     * head pointer for {@code (topic, partition_key)}. Rejects non-{@code FAILED} events loudly.
     *
     * @param eventId     outbox event UUID
     * @param requestedBy optional operator/actor identifier (for Item 4 audit wiring)
     * @param reason      optional replay reason (for Item 4 audit wiring)
     * @return updated {@link OutboxEvent} in {@code PENDING} state
     */
    public OutboxEvent replay(UUID eventId, String requestedBy, String reason) {
        Objects.requireNonNull(eventId, "eventId must not be null");
        return transactionTemplate.execute(txStatus -> {
            MapSqlParameterSource eventIdParams = new MapSqlParameterSource("eventId", eventId);

            List<EventPartitionRef> refs = jdbcTemplate.query(
                    lookupPartitionRefSql,
                    eventIdParams,
                    (rs, rowNum) -> new EventPartitionRef(
                            rs.getString("topic"),
                            rs.getString("partition_key")
                    )
            );
            if (refs.isEmpty()) {
                throw new OutboxEventNotFoundException(eventId);
            }
            EventPartitionRef ref = refs.getFirst();

            // Follow global lock order: advisory_lock -> outbox_partitions -> outbox_events
            String lockKey = OutboxWriter.advisoryLockKey(ref.topic(), ref.partitionKey());
            jdbcTemplate.query(
                    OutboxWriter.ADVISORY_LOCK_SQL,
                    new MapSqlParameterSource("lockKey", lockKey),
                    rs -> null
            );

            MapSqlParameterSource partitionParams = new MapSqlParameterSource()
                    .addValue("topic", ref.topic())
                    .addValue("partitionKey", ref.partitionKey());
            jdbcTemplate.query(lockPartitionSql, partitionParams, rs -> null);

            List<OutboxEvent> rows = jdbcTemplate.query(
                    selectForUpdateSql,
                    eventIdParams,
                    OutboxEventRowMapper.INSTANCE
            );
            if (rows.isEmpty()) {
                throw new OutboxEventNotFoundException(eventId);
            }

            OutboxEvent existing = rows.getFirst();
            if (existing.status() != OutboxStatus.FAILED) {
                throw new OutboxReplayNotAllowedException(eventId, existing.status());
            }

            Instant now = clock.instant();
            OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);

            MapSqlParameterSource updateParams = new MapSqlParameterSource()
                    .addValue("nextRetryAt", nowUtc)
                    .addValue("eventId", eventId);
            jdbcTemplate.update(resetToPendingSql, updateParams);

            List<EarliestEventRow> earliestRows = jdbcTemplate.query(
                    findEarliestActiveSql,
                    partitionParams,
                    (rs, rowNum) -> new EarliestEventRow(
                            rs.getLong("sequence_id"),
                            OutboxStatus.valueOf(rs.getString("status")),
                            rs.getObject("next_retry_at", OffsetDateTime.class).toInstant()
                    )
            );
            if (!earliestRows.isEmpty()) {
                EarliestEventRow earliest = earliestRows.getFirst();
                boolean isPending = earliest.status() == OutboxStatus.PENDING;
                MapSqlParameterSource headParams = new MapSqlParameterSource()
                        .addValue("topic", ref.topic())
                        .addValue("partitionKey", ref.partitionKey())
                        .addValue("headSequenceId", earliest.sequenceId())
                        .addValue("status", isPending ? "ACTIVE" : "BLOCKED")
                        .addValue(
                                "nextRetryAt",
                                isPending ? OffsetDateTime.ofInstant(earliest.nextRetryAt(), ZoneOffset.UTC) : null,
                                Types.TIMESTAMP_WITH_TIMEZONE
                        )
                        .addValue("updatedAt", nowUtc);
                jdbcTemplate.update(upsertPartitionHeadSql, headParams);
            }

            log.info(
                    "Replayed FAILED outbox event: event_id={}, partition_key={}, aggregate_id={}, requested_by={}, reason={}",
                    existing.eventId(),
                    existing.partitionKey(),
                    existing.aggregateId(),
                    requestedBy,
                    reason
            );

            return new OutboxEvent(
                    existing.sequenceId(),
                    existing.eventId(),
                    existing.aggregateType(),
                    existing.aggregateId(),
                    existing.partitionKey(),
                    existing.aggregateVersion(),
                    existing.eventType(),
                    existing.schemaVersion(),
                    existing.topic(),
                    existing.idempotencyKey(),
                    existing.correlationId(),
                    existing.causationId(),
                    existing.traceparent(),
                    existing.payload(),
                    OutboxStatus.PENDING,
                    0,
                    now,
                    null,
                    existing.occurredAt(),
                    existing.publishedAt(),
                    existing.createdAt()
            );
        });
    }
}

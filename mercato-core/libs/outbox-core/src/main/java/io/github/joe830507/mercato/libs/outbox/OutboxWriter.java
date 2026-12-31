package io.github.joe830507.mercato.libs.outbox;

import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

/**
 * Writes domain event envelopes into {@code outbox_events} and maintains the {@code outbox_partitions}
 * head pointer inside the caller's active PostgreSQL transaction. Enforces
 * {@link Propagation#MANDATORY} and verifies an active transaction so business state changes and
 * outbox writes always commit or roll back atomically.
 *
 * <p>Before inserting, acquires a transaction-scoped PostgreSQL advisory lock
 * ({@code pg_advisory_xact_lock(hashtextextended(:lockKey, 0))}) keyed by {@code (topic, partition_key)}
 * using a length-prefixed key ({@code topic.length() + ":" + topic + ":" + partitionKey}) so
 * {@code sequence_id} allocation order strictly matches commit order per {@code (topic, partition_key)}.
 * Callers emitting events for multiple distinct {@code (topic, partition_key)} pairs within a single
 * transaction should emit them in a consistent order to avoid cross-lock deadlocks.
 *
 * <p>An envelope without a {@code traceparent} gets the one of the current OpenTelemetry context,
 * sampled or not; without such a context it stays {@code null}. The column and the payload always agree.
 */
public class OutboxWriter {

    static final String ADVISORY_LOCK_SQL =
            "SELECT pg_advisory_xact_lock(hashtextextended(:lockKey, 0))";

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final String insertSql;
    private final String selectPartitionStatusSql;
    private final String upsertPartitionSql;

    public OutboxWriter(
            NamedParameterJdbcTemplate jdbcTemplate,
            ObjectMapper objectMapper,
            Clock clock,
            OutboxProperties properties
    ) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        Objects.requireNonNull(properties, "properties must not be null");

        String eventsTable = properties.getSchema() + ".outbox_events";
        String partitionsTable = properties.getSchema() + ".outbox_partitions";
        this.insertSql = """
                INSERT INTO %s (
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
                    payload,
                    status,
                    retry_count,
                    next_retry_at,
                    last_error,
                    occurred_at,
                    published_at,
                    created_at
                ) VALUES (
                    :eventId,
                    :aggregateType,
                    :aggregateId,
                    :partitionKey,
                    :aggregateVersion,
                    :eventType,
                    :schemaVersion,
                    :topic,
                    :idempotencyKey,
                    :correlationId,
                    :causationId,
                    :traceparent,
                    CAST(:payload AS jsonb),
                    :status,
                    0,
                    :nextRetryAt,
                    NULL,
                    :occurredAt,
                    NULL,
                    :createdAt
                )
                RETURNING sequence_id
                """.formatted(eventsTable);

        this.selectPartitionStatusSql = """
                SELECT status
                FROM %s
                WHERE topic = :topic
                  AND partition_key = :partitionKey
                """.formatted(partitionsTable);

        this.upsertPartitionSql = """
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
                    'ACTIVE',
                    :nextRetryAt,
                    NULL,
                    NULL,
                    :updatedAt
                )
                ON CONFLICT (topic, partition_key) DO UPDATE
                SET head_sequence_id = EXCLUDED.head_sequence_id,
                    status = 'ACTIVE',
                    next_retry_at = EXCLUDED.next_retry_at,
                    lease_until = NULL,
                    lease_owner = NULL,
                    updated_at = EXCLUDED.updated_at
                WHERE %s.status = 'IDLE'
                """.formatted(partitionsTable, partitionsTable);
    }

    static String advisoryLockKey(String topic, String partitionKey) {
        return topic.length() + ":" + topic + ":" + partitionKey;
    }

    /** {@code null} when the current context carries no valid span. */
    private static String currentTraceparent() {
        Map<String, String> headers = new HashMap<>();
        W3CTraceContextPropagator.getInstance().inject(Context.current(), headers, Map::put);
        return headers.get("traceparent");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public <T> OutboxEvent write(String topic, EventEnvelope<T> envelope) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException(
                    "OutboxWriter.write must be invoked within an active database transaction"
            );
        }
        if (topic == null || topic.isBlank()) {
            throw new IllegalArgumentException("topic must not be null or blank");
        }
        Objects.requireNonNull(envelope, "envelope must not be null");
        if (envelope.traceparent() == null) {
            envelope = envelope.withTraceparent(currentTraceparent());
        }

        String lockKey = advisoryLockKey(topic, envelope.partitionKey());
        jdbcTemplate.query(
                ADVISORY_LOCK_SQL,
                new MapSqlParameterSource("lockKey", lockKey),
                rs -> null
        );

        Instant now = clock.instant();
        OffsetDateTime nowUtc = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
        String payloadJson = objectMapper.writeValueAsString(envelope);

        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("eventId", envelope.eventId())
                .addValue("aggregateType", envelope.aggregateType())
                .addValue("aggregateId", envelope.aggregateId())
                .addValue("partitionKey", envelope.partitionKey())
                .addValue("aggregateVersion", envelope.aggregateVersion())
                .addValue("eventType", envelope.eventType())
                .addValue("schemaVersion", envelope.schemaVersion())
                .addValue("topic", topic)
                .addValue("idempotencyKey", envelope.idempotencyKey())
                .addValue("correlationId", envelope.correlationId())
                .addValue("causationId", envelope.causationId())
                .addValue("traceparent", envelope.traceparent())
                .addValue("payload", payloadJson)
                .addValue("status", OutboxStatus.PENDING.name())
                .addValue("nextRetryAt", nowUtc)
                .addValue("occurredAt", OffsetDateTime.ofInstant(envelope.occurredAt(), ZoneOffset.UTC))
                .addValue("createdAt", nowUtc);

        Long sequenceId = jdbcTemplate.queryForObject(insertSql, params, Long.class);
        if (sequenceId == null) {
            throw new IllegalStateException("Failed to obtain sequence_id for outbox event " + envelope.eventId());
        }

        // Avoid ON CONFLICT DO UPDATE row-locking an already ACTIVE/BLOCKED partition row
        // (PostgreSQL acquires a tuple lock on conflict before evaluating the WHERE clause),
        // which would otherwise block OutboxRelay Tx1b while a slow writer holds its transaction.
        // Because this writer already holds the per-(topic, partition_key) advisory lock,
        // Tx1b's non-blocking pg_try_advisory_xact_lock cannot transition ACTIVE -> IDLE until
        // this transaction commits.
        MapSqlParameterSource partitionLookupParams = new MapSqlParameterSource()
                .addValue("topic", topic)
                .addValue("partitionKey", envelope.partitionKey());
        java.util.List<String> existingStatuses = jdbcTemplate.queryForList(
                selectPartitionStatusSql,
                partitionLookupParams,
                String.class
        );
        if (existingStatuses.isEmpty() || "IDLE".equals(existingStatuses.getFirst())) {
            MapSqlParameterSource partitionParams = new MapSqlParameterSource()
                    .addValue("topic", topic)
                    .addValue("partitionKey", envelope.partitionKey())
                    .addValue("headSequenceId", sequenceId)
                    .addValue("nextRetryAt", nowUtc)
                    .addValue("updatedAt", nowUtc);
            jdbcTemplate.update(upsertPartitionSql, partitionParams);
        }

        return new OutboxEvent(
                sequenceId,
                envelope.eventId(),
                envelope.aggregateType(),
                envelope.aggregateId(),
                envelope.partitionKey(),
                envelope.aggregateVersion(),
                envelope.eventType(),
                envelope.schemaVersion(),
                topic,
                envelope.idempotencyKey(),
                envelope.correlationId(),
                envelope.causationId(),
                envelope.traceparent(),
                payloadJson,
                OutboxStatus.PENDING,
                0,
                now,
                null,
                envelope.occurredAt(),
                null,
                now
        );
    }
}

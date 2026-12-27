package io.github.joe830507.mercato.libs.outbox;

import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

/**
 * Writes domain event envelopes into {@code outbox_events} inside the caller's active PostgreSQL
 * transaction. Enforces {@link Propagation#MANDATORY} and verifies an active transaction so
 * business state changes and outbox writes always commit or roll back atomically.
 *
 * <p>Before inserting, acquires a transaction-scoped PostgreSQL advisory lock
 * ({@code pg_advisory_xact_lock(hashtextextended(:lockKey, 0))}) keyed by {@code (topic, partition_key)}
 * using a length-prefixed key ({@code topic.length() + ":" + topic + ":" + partitionKey}) so
 * {@code sequence_id} allocation order strictly matches commit order per {@code (topic, partition_key)}.
 * Callers emitting events for multiple distinct {@code (topic, partition_key)} pairs within a single
 * transaction should emit them in a consistent order to avoid cross-lock deadlocks.
 */
public class OutboxWriter {

    private static final String ADVISORY_LOCK_SQL =
            "SELECT pg_advisory_xact_lock(hashtextextended(:lockKey, 0))";

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final String insertSql;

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

        String table = properties.getSchema() + ".outbox_events";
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
                """.formatted(table);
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

        String lockKey = topic.length() + ":" + topic + ":" + envelope.partitionKey();
        jdbcTemplate.query(
                ADVISORY_LOCK_SQL,
                new MapSqlParameterSource("lockKey", lockKey),
                rs -> null
        );

        Instant now = clock.instant();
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
                .addValue("nextRetryAt", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .addValue("occurredAt", OffsetDateTime.ofInstant(envelope.occurredAt(), ZoneOffset.UTC))
                .addValue("createdAt", OffsetDateTime.ofInstant(now, ZoneOffset.UTC));

        Long sequenceId = jdbcTemplate.queryForObject(insertSql, params, Long.class);
        if (sequenceId == null) {
            throw new IllegalStateException("Failed to obtain sequence_id for outbox event " + envelope.eventId());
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

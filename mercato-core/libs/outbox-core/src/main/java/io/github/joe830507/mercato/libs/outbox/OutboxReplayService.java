package io.github.joe830507.mercato.libs.outbox;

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

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final Clock clock;
    private final String selectForUpdateSql;
    private final String resetToPendingSql;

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

        String table = properties.getSchema() + ".outbox_events";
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
                """.formatted(table);

        this.resetToPendingSql = """
                UPDATE %s
                SET status = 'PENDING',
                    retry_count = 0,
                    next_retry_at = :nextRetryAt,
                    last_error = NULL
                WHERE event_id = :eventId
                """.formatted(table);
    }

    public OutboxEvent replay(UUID eventId) {
        return replay(eventId, null, null);
    }

    /**
     * Resets a {@code FAILED} outbox event back to {@code PENDING} with {@code retry_count = 0}
     * and {@code next_retry_at = clock.instant()}. Rejects non-{@code FAILED} events loudly.
     *
     * @param eventId     outbox event UUID
     * @param requestedBy optional operator/actor identifier (for Item 4 audit wiring)
     * @param reason      optional replay reason (for Item 4 audit wiring)
     * @return updated {@link OutboxEvent} in {@code PENDING} state
     */
    public OutboxEvent replay(UUID eventId, String requestedBy, String reason) {
        Objects.requireNonNull(eventId, "eventId must not be null");
        return transactionTemplate.execute(txStatus -> {
            MapSqlParameterSource selectParams = new MapSqlParameterSource()
                    .addValue("eventId", eventId);

            List<OutboxEvent> rows = jdbcTemplate.query(
                    selectForUpdateSql,
                    selectParams,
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
            MapSqlParameterSource updateParams = new MapSqlParameterSource()
                    .addValue("nextRetryAt", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                    .addValue("eventId", eventId);
            jdbcTemplate.update(resetToPendingSql, updateParams);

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

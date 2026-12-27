package io.github.joe830507.mercato.libs.outbox;

import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Read-only cursor-paginated query helper for operational inspection of {@link OutboxStatus#FAILED}
 * outbox events (newest-first by {@code sequence_id}).
 * Keeps all SQL access to {@code mercato_outbox.outbox_events} strictly inside {@code libs/outbox-core}
 * and intentionally omits {@code payload} from the SQL projection so large payloads are never loaded.
 */
public class OutboxFailedEventQuery {

    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 100;

    private static final RowMapper<FailedOutboxEventSummary> SUMMARY_ROW_MAPPER = (rs, rowNum) -> {
        OffsetDateTime nextRetryAt = rs.getObject("next_retry_at", OffsetDateTime.class);
        OffsetDateTime occurredAt = rs.getObject("occurred_at", OffsetDateTime.class);
        OffsetDateTime publishedAt = rs.getObject("published_at", OffsetDateTime.class);
        OffsetDateTime createdAt = rs.getObject("created_at", OffsetDateTime.class);
        return new FailedOutboxEventSummary(
                rs.getLong("sequence_id"),
                rs.getObject("event_id", UUID.class),
                rs.getString("aggregate_type"),
                rs.getString("aggregate_id"),
                rs.getString("partition_key"),
                rs.getLong("aggregate_version"),
                rs.getString("event_type"),
                rs.getInt("schema_version"),
                rs.getString("topic"),
                rs.getString("idempotency_key"),
                rs.getString("correlation_id"),
                rs.getString("causation_id"),
                rs.getString("traceparent"),
                OutboxStatus.valueOf(rs.getString("status")),
                rs.getInt("retry_count"),
                nextRetryAt != null ? nextRetryAt.toInstant() : null,
                rs.getString("last_error"),
                occurredAt != null ? occurredAt.toInstant() : null,
                publishedAt != null ? publishedAt.toInstant() : null,
                createdAt != null ? createdAt.toInstant() : null
        );
    };

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final String selectFailedPageSql;

    public OutboxFailedEventQuery(NamedParameterJdbcTemplate jdbcTemplate, OutboxProperties properties) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        Objects.requireNonNull(properties, "properties must not be null");

        String table = properties.getSchema() + ".outbox_events";
        this.selectFailedPageSql = """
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
                    status,
                    retry_count,
                    next_retry_at,
                    last_error,
                    occurred_at,
                    published_at,
                    created_at
                FROM %s
                WHERE status = 'FAILED'
                  AND (:beforeSequenceId IS NULL OR sequence_id < :beforeSequenceId)
                ORDER BY sequence_id DESC
                LIMIT :limitPlusOne
                """.formatted(table);
    }

    public FailedEventPage findFailedEvents(Long beforeSequenceId, int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("beforeSequenceId", beforeSequenceId, Types.BIGINT)
                .addValue("limitPlusOne", limit + 1);

        List<FailedOutboxEventSummary> rows = jdbcTemplate.query(selectFailedPageSql, params, SUMMARY_ROW_MAPPER);
        boolean hasMore = rows.size() > limit;
        List<FailedOutboxEventSummary> pageItems = hasMore ? List.copyOf(rows.subList(0, limit)) : List.copyOf(rows);
        Long nextCursorSequenceId = hasMore && !pageItems.isEmpty()
                ? pageItems.getLast().sequenceId()
                : null;
        return new FailedEventPage(pageItems, nextCursorSequenceId, hasMore);
    }

    public record FailedEventPage(
            List<FailedOutboxEventSummary> items,
            Long nextCursorSequenceId,
            boolean hasMore
    ) {
    }

    public record FailedOutboxEventSummary(
            long sequenceId,
            UUID eventId,
            String aggregateType,
            String aggregateId,
            String partitionKey,
            long aggregateVersion,
            String eventType,
            int schemaVersion,
            String topic,
            String idempotencyKey,
            String correlationId,
            String causationId,
            String traceparent,
            OutboxStatus status,
            int retryCount,
            Instant nextRetryAt,
            String lastError,
            Instant occurredAt,
            Instant publishedAt,
            Instant createdAt
    ) {
    }
}

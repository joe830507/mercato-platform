package io.github.joe830507.mercato.libs.outbox;

import java.sql.Types;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Read-only cursor-paginated query helper for operational inspection of {@link OutboxStatus#FAILED}
 * outbox events (newest-first by {@code sequence_id}).
 * Keeps all SQL access to {@code mercato_outbox.outbox_events} strictly inside {@code libs/outbox-core}.
 */
public class OutboxFailedEventQuery {

    public static final int DEFAULT_LIMIT = 20;
    public static final int MAX_LIMIT = 100;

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
                    payload::text AS payload,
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

        List<OutboxEvent> rows = jdbcTemplate.query(selectFailedPageSql, params, OutboxEventRowMapper.INSTANCE);
        boolean hasMore = rows.size() > limit;
        List<OutboxEvent> pageItems = hasMore ? List.copyOf(rows.subList(0, limit)) : List.copyOf(rows);
        Long nextCursorSequenceId = hasMore && !pageItems.isEmpty()
                ? pageItems.getLast().sequenceId()
                : null;
        return new FailedEventPage(pageItems, nextCursorSequenceId, hasMore);
    }

    public record FailedEventPage(
            List<OutboxEvent> items,
            Long nextCursorSequenceId,
            boolean hasMore
    ) {
    }
}

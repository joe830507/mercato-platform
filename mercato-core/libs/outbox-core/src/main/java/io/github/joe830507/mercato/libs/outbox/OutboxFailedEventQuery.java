package io.github.joe830507.mercato.libs.outbox;

import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * Read-only query helper for operational inspection of outbox events by status (e.g. {@link OutboxStatus#FAILED}).
 * Keeps all SQL access to {@code mercato_outbox.outbox_events} strictly inside {@code libs/outbox-core}.
 */
public class OutboxFailedEventQuery {

    private static final int DEFAULT_LIMIT = 50;
    private static final int MAX_LIMIT = 200;

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final String selectByStatusSql;

    public OutboxFailedEventQuery(NamedParameterJdbcTemplate jdbcTemplate, OutboxProperties properties) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        Objects.requireNonNull(properties, "properties must not be null");

        String table = properties.getSchema() + ".outbox_events";
        this.selectByStatusSql = """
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
                WHERE status = :status
                ORDER BY sequence_id DESC
                LIMIT :limit
                """.formatted(table);
    }

    public List<OutboxEvent> findByStatus(OutboxStatus status, int limit) {
        Objects.requireNonNull(status, "status must not be null");
        int effectiveLimit = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("status", status.name())
                .addValue("limit", effectiveLimit);
        return jdbcTemplate.query(selectByStatusSql, params, OutboxEventRowMapper.INSTANCE);
    }
}

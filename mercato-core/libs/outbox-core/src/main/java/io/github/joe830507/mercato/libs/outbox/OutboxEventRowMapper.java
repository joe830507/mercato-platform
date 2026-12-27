package io.github.joe830507.mercato.libs.outbox;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;

final class OutboxEventRowMapper implements RowMapper<OutboxEvent> {

    static final OutboxEventRowMapper INSTANCE = new OutboxEventRowMapper();

    private OutboxEventRowMapper() {
    }

    @Override
    public OutboxEvent mapRow(ResultSet rs, int rowNum) throws SQLException {
        return new OutboxEvent(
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
                rs.getString("payload"),
                OutboxStatus.valueOf(rs.getString("status")),
                rs.getInt("retry_count"),
                toInstant(rs, "next_retry_at"),
                rs.getString("last_error"),
                toInstant(rs, "occurred_at"),
                toInstant(rs, "published_at"),
                toInstant(rs, "created_at")
        );
    }

    private static Instant toInstant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime odt = rs.getObject(column, OffsetDateTime.class);
        return odt != null ? odt.toInstant() : null;
    }
}

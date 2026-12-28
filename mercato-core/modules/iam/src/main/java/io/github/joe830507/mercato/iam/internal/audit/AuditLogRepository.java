package io.github.joe830507.mercato.iam.internal.audit;

import io.github.joe830507.mercato.iam.api.AuditLogRecord;
import io.github.joe830507.mercato.iam.api.AuditOutcome;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Append-only repository for {@code mercato_iam.audit_logs}.
 * Intentionally exposes only INSERT and read-only SELECT operations.
 */
@Repository
public class AuditLogRepository {

    private static final String INSERT_SQL = """
            INSERT INTO mercato_iam.audit_logs (
                audit_id,
                actor_id,
                actor_role,
                actor_realm,
                action,
                resource_type,
                resource_id,
                outcome,
                before_state,
                after_state,
                reason,
                metadata,
                correlation_id,
                trace_id,
                created_at
            ) VALUES (
                :auditId,
                :actorId,
                :actorRole,
                :actorRealm,
                :action,
                :resourceType,
                :resourceId,
                :outcome,
                CAST(:beforeState AS jsonb),
                CAST(:afterState AS jsonb),
                :reason,
                CAST(:metadata AS jsonb),
                :correlationId,
                :traceId,
                :createdAt
            )
            """;

    private static final RowMapper<AuditLogRecord> ROW_MAPPER = (rs, rowNum) -> new AuditLogRecord(
            rs.getObject("audit_id", UUID.class),
            rs.getString("actor_id"),
            rs.getString("actor_role"),
            rs.getString("actor_realm"),
            rs.getString("action"),
            rs.getString("resource_type"),
            rs.getString("resource_id"),
            AuditOutcome.valueOf(rs.getString("outcome")),
            rs.getString("before_state"),
            rs.getString("after_state"),
            rs.getString("reason"),
            rs.getString("metadata"),
            rs.getString("correlation_id"),
            rs.getString("trace_id"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant()
    );

    private final NamedParameterJdbcTemplate jdbcTemplate;

    public AuditLogRepository(NamedParameterJdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
    }

    public AuditLogRecord insert(
            UUID auditId,
            String actorId,
            String actorRole,
            String actorRealm,
            String action,
            String resourceType,
            String resourceId,
            AuditOutcome outcome,
            String beforeStateJson,
            String afterStateJson,
            String reason,
            String metadataJson,
            String correlationId,
            String traceId,
            Instant createdAt
    ) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("auditId", auditId)
                .addValue("actorId", actorId)
                .addValue("actorRole", actorRole)
                .addValue("actorRealm", actorRealm)
                .addValue("action", action)
                .addValue("resourceType", resourceType)
                .addValue("resourceId", resourceId)
                .addValue("outcome", outcome.name())
                .addValue("beforeState", beforeStateJson, Types.VARCHAR)
                .addValue("afterState", afterStateJson, Types.VARCHAR)
                .addValue("reason", reason, Types.VARCHAR)
                .addValue("metadata", metadataJson, Types.VARCHAR)
                .addValue("correlationId", correlationId)
                .addValue("traceId", traceId, Types.VARCHAR)
                .addValue("createdAt", OffsetDateTime.ofInstant(createdAt, ZoneOffset.UTC));

        jdbcTemplate.update(INSERT_SQL, params);

        return new AuditLogRecord(
                auditId,
                actorId,
                actorRole,
                actorRealm,
                action,
                resourceType,
                resourceId,
                outcome,
                beforeStateJson,
                afterStateJson,
                reason,
                metadataJson,
                correlationId,
                traceId,
                createdAt
        );
    }

    public List<AuditLogRecord> findRecent(
            String actorId,
            String resourceType,
            String resourceId,
            AuditOutcome outcome,
            int limit
    ) {
        StringBuilder sql = new StringBuilder("""
                SELECT
                    audit_id,
                    actor_id,
                    actor_role,
                    actor_realm,
                    action,
                    resource_type,
                    resource_id,
                    outcome,
                    before_state::text AS before_state,
                    after_state::text AS after_state,
                    reason,
                    metadata::text AS metadata,
                    correlation_id,
                    trace_id,
                    created_at
                FROM mercato_iam.audit_logs
                WHERE 1 = 1
                """);

        MapSqlParameterSource params = new MapSqlParameterSource();
        if (actorId != null && !actorId.isBlank()) {
            sql.append(" AND actor_id = :actorId");
            params.addValue("actorId", actorId);
        }
        if (resourceType != null && !resourceType.isBlank()) {
            sql.append(" AND resource_type = :resourceType");
            params.addValue("resourceType", resourceType);
        }
        if (resourceId != null && !resourceId.isBlank()) {
            sql.append(" AND resource_id = :resourceId");
            params.addValue("resourceId", resourceId);
        }
        if (outcome != null) {
            sql.append(" AND outcome = :outcome");
            params.addValue("outcome", outcome.name());
        }

        sql.append(" ORDER BY created_at DESC, audit_id DESC LIMIT :limit");
        params.addValue("limit", Math.min(Math.max(limit, 1), 200));

        return jdbcTemplate.query(sql.toString(), params, ROW_MAPPER);
    }
}

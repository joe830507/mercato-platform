package io.github.joe830507.mercato.iam.internal.audit;

import static io.github.joe830507.mercato.iam.internal.jooq.Tables.AUDIT_CLIENT_INFO;
import static io.github.joe830507.mercato.iam.internal.jooq.Tables.AUDIT_LOGS;
import static org.jooq.impl.DSL.coalesce;
import static org.jooq.impl.DSL.currentInstant;
import static org.jooq.impl.DSL.noCondition;
import static org.jooq.impl.DSL.row;
import static org.jooq.impl.DSL.select;

import io.github.joe830507.mercato.iam.api.AuditLogRecord;
import io.github.joe830507.mercato.iam.api.AuditOutcome;
import io.github.joe830507.mercato.iam.api.AuditSource;
import io.github.joe830507.mercato.iam.internal.jooq.tables.records.AuditLogsRecord;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.jooq.InsertSetMoreStep;
import org.jooq.JSONB;
import org.jooq.Select;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Repository for {@code mercato_iam.audit_logs}, which only allows INSERT and SELECT, and for the
 * client details in {@code mercato_iam.audit_client_info}, which are deleted once expired.
 */
@Repository
public class AuditLogRepository {

    /** Must stay the same expression as in {@code idx_audit_logs_event_time}, or the index is not used. */
    private static final Field<Instant> EVENT_TIME = coalesce(AUDIT_LOGS.OCCURRED_AT, AUDIT_LOGS.CREATED_AT);

    private static final TypeReference<LinkedHashMap<String, Object>> JSON_OBJECT = new TypeReference<>() {
    };

    private final DSLContext dsl;
    private final ObjectMapper objectMapper;

    public AuditLogRepository(DSLContext dsl, ObjectMapper objectMapper) {
        this.dsl = Objects.requireNonNull(dsl, "dsl must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public void insert(AuditLogRecord auditLog, String sourceEventKey) {
        insertStatement(auditLog, sourceEventKey).execute();
    }

    /**
     * Returns {@code false} and changes nothing if the event is already stored.
     */
    public boolean insertIfNew(AuditLogRecord auditLog, String sourceEventKey) {
        // Must repeat the condition of uq_audit_logs_source_event, or PostgreSQL does not find the index.
        return insertStatement(auditLog, sourceEventKey)
                .onConflict(AUDIT_LOGS.SOURCE, AUDIT_LOGS.SOURCE_EVENT_KEY)
                .where(AUDIT_LOGS.SOURCE_EVENT_KEY.isNotNull())
                .doNothing()
                .execute() == 1;
    }

    /** Returns which of the given Keycloak events are already stored. */
    public Set<String> findKeycloakEventKeys(Collection<String> sourceEventKeys) {
        return dsl.select(AUDIT_LOGS.SOURCE_EVENT_KEY)
                .from(AUDIT_LOGS)
                .where(AUDIT_LOGS.SOURCE.eq(AuditSource.KEYCLOAK.name()),
                        AUDIT_LOGS.SOURCE_EVENT_KEY.in(sourceEventKeys))
                .fetchSet(AUDIT_LOGS.SOURCE_EVENT_KEY);
    }

    /** Whether Keycloak reported the action on the account at or before the given time. */
    public boolean hasKeycloakEvent(String accountId, String action, Instant until) {
        return dsl.fetchExists(AUDIT_LOGS,
                AUDIT_LOGS.RESOURCE_TYPE.eq("account"),
                AUDIT_LOGS.RESOURCE_ID.eq(accountId),
                AUDIT_LOGS.ACTION.eq(action),
                AUDIT_LOGS.SOURCE.eq(AuditSource.KEYCLOAK.name()),
                AUDIT_LOGS.OCCURRED_AT.le(until));
    }

    private InsertSetMoreStep<AuditLogsRecord> insertStatement(AuditLogRecord auditLog, String sourceEventKey) {
        return dsl.insertInto(AUDIT_LOGS)
                .set(AUDIT_LOGS.AUDIT_ID, auditLog.auditId())
                .set(AUDIT_LOGS.ACTOR_ID, auditLog.actorId())
                .set(AUDIT_LOGS.ACTOR_ROLE, auditLog.actorRole())
                .set(AUDIT_LOGS.ACTOR_REALM, auditLog.actorRealm())
                .set(AUDIT_LOGS.ACTION, auditLog.action())
                .set(AUDIT_LOGS.RESOURCE_TYPE, auditLog.resourceType())
                .set(AUDIT_LOGS.RESOURCE_ID, auditLog.resourceId())
                .set(AUDIT_LOGS.OUTCOME, auditLog.outcome().name())
                .set(AUDIT_LOGS.BEFORE_STATE, toJsonb(auditLog.beforeState()))
                .set(AUDIT_LOGS.AFTER_STATE, toJsonb(auditLog.afterState()))
                .set(AUDIT_LOGS.REASON, auditLog.reason())
                .set(AUDIT_LOGS.METADATA, toJsonb(auditLog.metadata()))
                .set(AUDIT_LOGS.CORRELATION_ID, auditLog.correlationId())
                .set(AUDIT_LOGS.TRACE_ID, auditLog.traceId())
                .set(AUDIT_LOGS.SOURCE, auditLog.source().name())
                .set(AUDIT_LOGS.SOURCE_EVENT_KEY, sourceEventKey)
                .set(AUDIT_LOGS.OCCURRED_AT, auditLog.occurredAt())
                .set(AUDIT_LOGS.CREATED_AT, auditLog.createdAt());
    }

    public void insertClientInfo(UUID auditId, String ipAddress, String userAgent, Instant purgeAfter) {
        dsl.insertInto(AUDIT_CLIENT_INFO)
                .set(AUDIT_CLIENT_INFO.AUDIT_ID, auditId)
                .set(AUDIT_CLIENT_INFO.IP_ADDRESS, ipAddress)
                .set(AUDIT_CLIENT_INFO.USER_AGENT, userAgent)
                .set(AUDIT_CLIENT_INFO.PURGE_AFTER, purgeAfter)
                .execute();
    }

    /**
     * Deletes up to {@code limit} expired client details and returns how many. Uses database time, like the
     * trigger that rejects early deletes. Rows that another instance is deleting are skipped.
     */
    public int deleteExpiredClientInfo(int limit) {
        return dsl.deleteFrom(AUDIT_CLIENT_INFO)
                .where(AUDIT_CLIENT_INFO.AUDIT_ID.in(select(AUDIT_CLIENT_INFO.AUDIT_ID)
                        .from(AUDIT_CLIENT_INFO)
                        .where(AUDIT_CLIENT_INFO.PURGE_AFTER.le(currentInstant()))
                        .orderBy(AUDIT_CLIENT_INFO.PURGE_AFTER)
                        .limit(limit)
                        .forUpdate()
                        .skipLocked()))
                .execute();
    }

    /**
     * Returns matching rows from newest to oldest event time.
     */
    public List<AuditLogRecord> find(AuditLogQuery query, int limit) {
        return pageQuery(query, limit).fetch(this::toAuditLogRecord);
    }

    Select<AuditLogsRecord> pageQuery(AuditLogQuery query, int limit) {
        Condition condition = noCondition();
        if (query.actorId() != null) {
            condition = condition.and(AUDIT_LOGS.ACTOR_ID.eq(query.actorId()));
        }
        if (query.resourceType() != null) {
            condition = condition.and(AUDIT_LOGS.RESOURCE_TYPE.eq(query.resourceType()));
        }
        if (query.resourceId() != null) {
            condition = condition.and(AUDIT_LOGS.RESOURCE_ID.eq(query.resourceId()));
        }
        if (query.outcome() != null) {
            condition = condition.and(AUDIT_LOGS.OUTCOME.eq(query.outcome().name()));
        }
        if (query.from() != null) {
            condition = condition.and(EVENT_TIME.ge(query.from()));
        }
        if (query.to() != null) {
            condition = condition.and(EVENT_TIME.lt(query.to()));
        }
        if (query.after() != null) {
            condition = condition.and(row(EVENT_TIME, AUDIT_LOGS.AUDIT_ID)
                    .lt(query.after().eventTime(), query.after().auditId()));
        }
        return dsl.selectFrom(AUDIT_LOGS)
                .where(condition)
                .orderBy(EVENT_TIME.desc(), AUDIT_LOGS.AUDIT_ID.desc())
                .limit(limit);
    }

    private AuditLogRecord toAuditLogRecord(AuditLogsRecord row) {
        return new AuditLogRecord(
                row.getAuditId(),
                row.getActorId(),
                row.getActorRole(),
                row.getActorRealm(),
                row.getAction(),
                row.getResourceType(),
                row.getResourceId(),
                AuditOutcome.valueOf(row.getOutcome()),
                fromJsonb(row.getBeforeState()),
                fromJsonb(row.getAfterState()),
                row.getReason(),
                fromJsonb(row.getMetadata()),
                row.getCorrelationId(),
                row.getTraceId(),
                AuditSource.valueOf(row.getSource()),
                row.getOccurredAt(),
                row.getCreatedAt()
        );
    }

    private JSONB toJsonb(Map<String, Object> value) {
        return value == null ? null : JSONB.valueOf(objectMapper.writeValueAsString(value));
    }

    private Map<String, Object> fromJsonb(JSONB value) {
        return value == null ? null : objectMapper.readValue(value.data(), JSON_OBJECT);
    }
}

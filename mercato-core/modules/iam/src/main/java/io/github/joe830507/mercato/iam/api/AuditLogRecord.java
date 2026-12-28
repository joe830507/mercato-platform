package io.github.joe830507.mercato.iam.api;

import java.time.Instant;
import java.util.UUID;

/**
 * Immutable persisted audit log row returned from {@link AuditLogWriter} and read-only queries.
 */
public record AuditLogRecord(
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
}

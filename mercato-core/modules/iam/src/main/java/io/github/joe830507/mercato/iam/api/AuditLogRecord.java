package io.github.joe830507.mercato.iam.api;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Persisted audit log row returned from {@link AuditLogWriter} and the audit log API.
 * The client IP address and User-Agent are left out on purpose, because the API must not expose them.
 *
 * @param occurredAt when the event happened; only set for events pulled from Keycloak
 * @param createdAt  when the row was written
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
        Map<String, Object> beforeState,
        Map<String, Object> afterState,
        String reason,
        Map<String, Object> metadata,
        String correlationId,
        String traceId,
        AuditSource source,
        Instant occurredAt,
        Instant createdAt
) {
}

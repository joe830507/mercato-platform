package io.github.joe830507.mercato.iam.api;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Input payload for appending an immutable audit log entry.
 * Callers must never place bearer tokens, secrets, or sensitive PII in {@code reason} or {@code metadata}.
 *
 * @param source         where the action happened; {@link AuditSource#MERCATO} when null
 * @param sourceEventKey deduplication key of a Keycloak event; null for {@link AuditSource#MERCATO}
 * @param occurredAt     when a Keycloak event happened; null for {@link AuditSource#MERCATO}
 * @param ipAddress      client IP address; when null, a Mercato entry takes it from the current HTTP request
 * @param userAgent      client User-Agent; when null, a Mercato entry takes it from the current HTTP request
 */
public record AuditLogEntry(
        String actorId,
        String actorRole,
        String actorRealm,
        String action,
        String resourceType,
        String resourceId,
        Map<String, Object> beforeState,
        Map<String, Object> afterState,
        String reason,
        Map<String, Object> metadata,
        String correlationId,
        String traceId,
        AuditSource source,
        String sourceEventKey,
        Instant occurredAt,
        String ipAddress,
        String userAgent
) {

    public AuditLogEntry {
        requireNonBlank(actorId, "actorId");
        requireNonBlank(actorRole, "actorRole");
        requireNonBlank(actorRealm, "actorRealm");
        requireNonBlank(action, "action");
        requireNonBlank(resourceType, "resourceType");
        requireNonBlank(resourceId, "resourceId");
        requireNonBlank(correlationId, "correlationId");
        beforeState = immutableCopy(beforeState);
        afterState = immutableCopy(afterState);
        metadata = immutableCopy(metadata);
        source = source == null ? AuditSource.MERCATO : source;
        boolean fromKeycloak = source == AuditSource.KEYCLOAK;
        if (fromKeycloak != (sourceEventKey != null) || fromKeycloak != (occurredAt != null)) {
            throw new IllegalArgumentException(
                    "sourceEventKey and occurredAt are required for KEYCLOAK entries and not allowed otherwise");
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    private static void requireNonBlank(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be null or blank");
        }
    }

    private static Map<String, Object> immutableCopy(Map<String, Object> map) {
        if (map == null) {
            return null;
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(map));
    }

    public static final class Builder {
        private List<String> actorRoles;
        private String actorId;
        private String actorRole;
        private String actorRealm;
        private String action;
        private String resourceType;
        private String resourceId;
        private Map<String, Object> beforeState;
        private Map<String, Object> afterState;
        private String reason;
        private Map<String, Object> metadata;
        private String correlationId;
        private String traceId;
        private AuditSource source;
        private String sourceEventKey;
        private Instant occurredAt;
        private String ipAddress;
        private String userAgent;

        private Builder() {
        }

        /**
         * Also records all of the actor's roles as {@code actorRoles} in the metadata.
         */
        public Builder actor(AuthenticatedActor actor) {
            this.actorRoles = actor.roleCodes().stream().sorted().toList();
            this.metadata = withActorRoles(this.metadata);
            this.actorId = actor.subjectId();
            this.actorRole = actor.primaryRole();
            this.actorRealm = actor.realm().realmName();
            this.correlationId = actor.correlationId();
            this.traceId = actor.traceId();
            return this;
        }

        public Builder actorId(String actorId) {
            this.actorId = actorId;
            return this;
        }

        public Builder actorRole(String actorRole) {
            this.actorRole = actorRole;
            return this;
        }

        public Builder actorRealm(String actorRealm) {
            this.actorRealm = actorRealm;
            return this;
        }

        public Builder action(String action) {
            this.action = action;
            return this;
        }

        public Builder resourceType(String resourceType) {
            this.resourceType = resourceType;
            return this;
        }

        public Builder resourceId(String resourceId) {
            this.resourceId = resourceId;
            return this;
        }

        public Builder beforeState(Map<String, Object> beforeState) {
            this.beforeState = beforeState;
            return this;
        }

        public Builder afterState(Map<String, Object> afterState) {
            this.afterState = afterState;
            return this;
        }

        public Builder reason(String reason) {
            this.reason = reason;
            return this;
        }

        public Builder metadata(Map<String, Object> metadata) {
            this.metadata = withActorRoles(metadata);
            return this;
        }

        private Map<String, Object> withActorRoles(Map<String, Object> metadata) {
            if (actorRoles == null) {
                return metadata;
            }
            Map<String, Object> result = metadata == null ? new LinkedHashMap<>() : new LinkedHashMap<>(metadata);
            result.put("actorRoles", actorRoles);
            return result;
        }

        public Builder correlationId(String correlationId) {
            this.correlationId = correlationId;
            return this;
        }

        public Builder traceId(String traceId) {
            this.traceId = traceId;
            return this;
        }

        /**
         * Marks the entry as an event pulled from Keycloak.
         */
        public Builder keycloakEvent(String sourceEventKey, Instant occurredAt) {
            this.source = AuditSource.KEYCLOAK;
            this.sourceEventKey = sourceEventKey;
            this.occurredAt = occurredAt;
            return this;
        }

        public Builder ipAddress(String ipAddress) {
            this.ipAddress = ipAddress;
            return this;
        }

        public Builder userAgent(String userAgent) {
            this.userAgent = userAgent;
            return this;
        }

        public AuditLogEntry build() {
            return new AuditLogEntry(
                    actorId,
                    actorRole,
                    actorRealm,
                    action,
                    resourceType,
                    resourceId,
                    beforeState,
                    afterState,
                    reason,
                    metadata,
                    correlationId,
                    traceId,
                    source,
                    sourceEventKey,
                    occurredAt,
                    ipAddress,
                    userAgent
            );
        }
    }
}

package io.github.joe830507.mercato.iam.internal.sync;

import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ACCOUNT_ROLES;
import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ROLES;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditOutcome;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.internal.audit.AuditLogRepository;
import io.github.joe830507.mercato.iam.internal.audit.DefaultAuditLogWriter;
import io.github.joe830507.mercato.iam.internal.security.LogSanitizer;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakEventCursorRepository.Cursor;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jooq.DSLContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Turns Keycloak events into audit logs (section 6 of the IAM design). Everything not named there is dropped; above
 * all {@code details.username}, which is whatever somebody typed, possibly a password.
 */
@Component
class KeycloakEventRecorder {

    /** Event types that become audit logs. Keycloak must be set up to store all of them. */
    static final Set<String> USER_EVENT_TYPES = Set.of(
            "REGISTER", "LOGIN", "LOGIN_ERROR", "USER_DISABLED_BY_TEMPORARY_LOCKOUT", "LOGOUT",
            "UPDATE_CREDENTIAL", "REMOVE_CREDENTIAL", "SEND_RESET_PASSWORD");

    private static final String SYSTEM = "SYSTEM";
    private static final String UNKNOWN = "unknown";
    private static final String REGISTER = "REGISTER";
    private static final String PASSWORD_CHANGED = "PASSWORD_CHANGED";
    private static final Pattern USER_PATH = Pattern.compile("(?:^|/)users/([^/]+)");

    private static final Logger log = LoggerFactory.getLogger(KeycloakEventRecorder.class);

    /** Another instance has taken over the cursor, so nothing more may be written. */
    static class LeaseLostException extends RuntimeException {
    }

    private final DSLContext dsl;
    private final KeycloakEventCursorRepository cursors;
    private final AuditLogRepository auditLogs;
    private final DefaultAuditLogWriter writer;
    private final TransactionTemplate transaction;

    KeycloakEventRecorder(
            DSLContext dsl,
            KeycloakEventCursorRepository cursors,
            AuditLogRepository auditLogs,
            DefaultAuditLogWriter writer,
            PlatformTransactionManager transactionManager
    ) {
        this.dsl = dsl;
        this.cursors = cursors;
        this.auditLogs = auditLogs;
        this.writer = writer;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /** Whether nobody can tell which account it was about. Anyone can cause these, so they are only logged (D12). */
    static boolean isAnonymousLoginFailure(JsonNode event) {
        return "LOGIN_ERROR".equals(text(event, "type")) && text(event, "userId").isEmpty();
    }

    static Instant timeOf(JsonNode event) {
        return Instant.ofEpochMilli(event.path("time").asLong());
    }

    static String text(JsonNode node, String field) {
        return node.path(field).asString("").strip();
    }

    /**
     * Stores one page in one transaction and extends the lease.
     *
     * @param syncUserId the user id of the client with which this application changes Keycloak; only used for
     *                   admin events
     * @return the events that were not stored before
     * @throws LeaseLostException if another instance has taken over; nothing is stored then
     */
    List<JsonNode> record(Cursor cursor, Duration lease, List<JsonNode> events, String syncUserId) {
        return transaction.execute(tx -> {
            if (!cursors.renew(cursor, lease)) {
                throw new LeaseLostException();
            }
            Map<String, JsonNode> byKey = new LinkedHashMap<>();
            events.stream()
                    .filter(event -> !isAnonymousLoginFailure(event))
                    .forEach(event -> byKey.putIfAbsent(sourceEventKey(event), event));
            // Every pull overlaps the one before, so most events are usually known.
            byKey.keySet().removeAll(auditLogs.findKeycloakEventKeys(byKey.keySet()));
            Map<String, String> roles = cursor.stream() == KeycloakEventStream.USER
                    ? primaryRoles(byKey.values().stream().map(event -> text(event, "userId")).toList())
                    : Map.of();

            List<JsonNode> added = new ArrayList<>();
            byKey.forEach((key, event) -> {
                boolean isNew = cursor.stream() == KeycloakEventStream.USER
                        ? recordUserEvent(cursor.realm(), key, event, roles)
                        : recordAdminEvent(cursor.realm(), key, event, syncUserId);
                if (isNew) {
                    added.add(event);
                }
            });
            return added;
        });
    }

    /**
     * Moves the cursor and releases the lease.
     *
     * @param gapEnd if not null, events between the cursor and this time have expired in Keycloak unseen, which is
     *               recorded in the same transaction
     * @throws LeaseLostException if another instance has taken over; nothing is stored then
     */
    void complete(Cursor cursor, Instant pulledUntil, Instant gapEnd) {
        transaction.executeWithoutResult(tx -> {
            if (!cursors.complete(cursor, pulledUntil)) {
                throw new LeaseLostException();
            }
            if (gapEnd != null) {
                recordGap(cursor, gapEnd);
            }
        });
    }

    private void recordGap(Cursor cursor, Instant gapEnd) {
        String stream = cursor.realm().realmName() + ":" + cursor.stream();
        writer.recordKeycloakEvent(bySystem(AuditLogEntry.builder())
                .keycloakEvent("gap:" + stream + ":" + cursor.pulledUntil().toEpochMilli(), cursor.pulledUntil())
                .correlationId("gap:" + stream + ":" + cursor.pulledUntil().toEpochMilli())
                .action("AUDIT_EVENT_GAP")
                .resourceType("keycloak_event_stream")
                .resourceId(stream)
                .metadata(Map.of(
                        "realm", cursor.realm().realmName(),
                        "gapFrom", cursor.pulledUntil().toString(),
                        "gapTo", gapEnd.toString()))
                .build(), AuditOutcome.FAILED);
    }

    private boolean recordUserEvent(ActorRealm realm, String key, JsonNode event, Map<String, String> roles) {
        String type = text(event, "type");
        String action = switch (type) {
            case "LOGIN_ERROR" -> "LOGIN";
            case "USER_DISABLED_BY_TEMPORARY_LOCKOUT" -> "ACCOUNT_LOCKED";
            case "SEND_RESET_PASSWORD" -> "PASSWORD_RESET_REQUESTED";
            case "UPDATE_CREDENTIAL" -> isPassword(event) ? PASSWORD_CHANGED : "MFA_CHANGED";
            case "REMOVE_CREDENTIAL" -> isPassword(event) ? PASSWORD_CHANGED : "MFA_REMOVED";
            case REGISTER, "LOGIN", "LOGOUT" -> type;
            default -> null;
        };
        if (action == null) {
            return false;
        }
        String userId = required(event, "userId", key);
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("realm", realm.realmName());
        boolean failed = type.equals("LOGIN_ERROR");
        if (failed) {
            metadata.put("error", text(event, "error"));
        }
        if (failed || type.equals(REGISTER) || type.equals("SEND_RESET_PASSWORD")) {
            // Whoever it was only claimed to own the account.
            metadata.put("actorVerified", false);
        }
        if (type.equals("UPDATE_CREDENTIAL") && isPassword(event) && isInitialCredential(userId, timeOf(event))) {
            metadata.put("initialCredential", true);
        }
        AuditLogEntry.Builder entry = entry(key, event).ipAddress(text(event, "ipAddress"));
        if (action.equals("ACCOUNT_LOCKED")) {
            bySystem(entry);
        } else {
            entry.actorId(userId).actorRole(roles.getOrDefault(userId, "NONE")).actorRealm(realm.realmName());
        }
        return writer.recordKeycloakEvent(entry
                .action(action)
                .resourceType("account")
                .resourceId(userId)
                .metadata(metadata)
                .build(), failed ? AuditOutcome.FAILED : AuditOutcome.SUCCESS);
    }

    private boolean recordAdminEvent(ActorRealm realm, String key, JsonNode event, String syncUserId) {
        JsonNode auth = event.path("authDetails");
        String path = text(event, "resourcePath");
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("realm", realm.realmName());
        metadata.put("operationType", text(event, "operationType"));
        if (!path.isEmpty()) {
            metadata.put("resourcePath", path);
        }

        AuditLogEntry.Builder entry = entry(key, event).ipAddress(text(auth, "ipAddress"));
        String actorId = required(auth, "userId", key);
        if (actorId.equals(syncUserId)) {
            bySystem(entry);
        } else {
            boolean sameRealm = text(auth, "realmId").equals(text(event, "realmId"));
            entry.actorId(actorId).actorRole("KEYCLOAK_ADMIN").actorRealm(sameRealm ? realm.realmName() : "master");
        }

        Matcher user = USER_PATH.matcher(path);
        if (text(event, "resourceType").equals("USER_PROFILE")) {
            // Which fields users have. Its path "users/profile" looks like that of a user.
            entry.resourceType("keycloak_user_profile").resourceId(realm.realmName());
        } else if (user.find()) {
            entry.resourceType("account").resourceId(user.group(1));
        } else {
            String[] segments = path.split("/");
            // Without a second segment, as in "logout-all", the change is about the realm itself.
            entry.resourceType("keycloak_" + required(event, "resourceType", key).toLowerCase(Locale.ROOT))
                    .resourceId(segments.length > 1 && !segments[1].isBlank() ? segments[1] : realm.realmName());
        }
        return writer.recordKeycloakEvent(
                entry.action("KEYCLOAK_ADMIN_CHANGE").metadata(metadata).build(), AuditOutcome.SUCCESS);
    }

    /**
     * Keycloak reports the first password and later ones alike. This is a guess from earlier events, for reading
     * only: nothing may depend on it.
     */
    private boolean isInitialCredential(String userId, Instant time) {
        return auditLogs.hasKeycloakEvent(userId, REGISTER, time)
                && !auditLogs.hasKeycloakEvent(userId, PASSWORD_CHANGED, time);
    }

    private static boolean isPassword(JsonNode event) {
        return "password".equals(text(event.path("details"), "credential_type"));
    }

    private static AuditLogEntry.Builder entry(String key, JsonNode event) {
        return AuditLogEntry.builder().keycloakEvent(key, timeOf(event)).correlationId(key);
    }

    private static AuditLogEntry.Builder bySystem(AuditLogEntry.Builder entry) {
        return entry.actorId(SYSTEM).actorRole(SYSTEM).actorRealm(SYSTEM);
    }

    /** An incomplete event is still worth keeping. */
    private static String required(JsonNode node, String field, String key) {
        String value = text(node, field);
        if (value.isEmpty()) {
            log.error("KEYCLOAK_EVENT_INCOMPLETE: event {} has no {}", LogSanitizer.sanitize(key), field);
            return UNKNOWN;
        }
        return value;
    }

    private static String sourceEventKey(JsonNode event) {
        String id = text(event, "id");
        if (id.isEmpty()) {
            // The same event must get the same key each time it is read, and others a different one.
            id = UUID.nameUUIDFromBytes(event.toString().getBytes(StandardCharsets.UTF_8)).toString();
            log.error("KEYCLOAK_EVENT_INCOMPLETE: an event has no id, stored as kc_{}", id);
        }
        return "kc_" + id;
    }

    /** Roles as of now, because Keycloak does not know them. Accounts without a role are left out. */
    private Map<String, String> primaryRoles(List<String> accountIds) {
        Map<String, Set<String>> codes = new LinkedHashMap<>();
        dsl.select(ACCOUNT_ROLES.ACCOUNT_ID, ROLES.ROLE_CODE)
                .from(ACCOUNT_ROLES)
                .join(ROLES).on(ROLES.ROLE_ID.eq(ACCOUNT_ROLES.ROLE_ID))
                .where(ACCOUNT_ROLES.ACCOUNT_ID.in(new HashSet<>(accountIds)))
                .forEach(row -> codes.computeIfAbsent(row.value1(), id -> new HashSet<>()).add(row.value2()));
        Map<String, String> primary = new LinkedHashMap<>();
        codes.forEach((accountId, roleCodes) -> primary.put(accountId, AuthenticatedActor.primaryRole(roleCodes)));
        return primary;
    }
}

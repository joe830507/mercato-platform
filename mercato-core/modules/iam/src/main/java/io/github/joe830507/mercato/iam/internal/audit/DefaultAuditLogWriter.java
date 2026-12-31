package io.github.joe830507.mercato.iam.internal.audit;

import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogRecord;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuditOutcome;
import io.github.joe830507.mercato.iam.api.AuditSource;
import io.github.joe830507.mercato.iam.internal.security.LogSanitizer;
import io.github.joe830507.mercato.iam.internal.security.MercatoAccessDeniedHandler;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.ObjectMapper;

/**
 * Default PostgreSQL implementation of {@link AuditLogWriter} with dual transaction semantics
 * and centralized column-length / control-character sanitization matching {@code mercato_iam.audit_logs}.
 * The client IP address and User-Agent go to {@code mercato_iam.audit_client_info} in the same
 * transaction, so that they can expire while the audit row stays immutable.
 */
@Service
public class DefaultAuditLogWriter implements AuditLogWriter {

    public static final String SENSITIVE_FIELD_BLOCKED_METRIC = "mercato_iam_sensitive_field_blocked_total";

    static final Duration CLIENT_INFO_RETENTION = Duration.ofDays(180);

    private static final Logger log = LoggerFactory.getLogger(DefaultAuditLogWriter.class);

    private static final int MAX_ACTOR_ID_LENGTH = 128;
    private static final int MAX_ACTOR_ROLE_LENGTH = 64;
    private static final int MAX_ACTOR_REALM_LENGTH = 64;
    private static final int MAX_ACTION_LENGTH = 128;
    private static final int MAX_RESOURCE_TYPE_LENGTH = 64;
    private static final int MAX_RESOURCE_ID_LENGTH = 128;
    private static final int MAX_REASON_LENGTH = 512;
    private static final int MAX_CORRELATION_ID_LENGTH = 128;
    private static final int MAX_TRACE_ID_LENGTH = 64;
    private static final int MAX_SOURCE_EVENT_KEY_LENGTH = 64;
    private static final int MAX_IP_ADDRESS_LENGTH = 45;
    private static final int MAX_USER_AGENT_LENGTH = 512;

    private final AuditLogRepository repository;
    private final AuditFieldFilter fieldFilter;
    private final Clock clock;
    private final UuidV7Generator uuidGenerator;
    private final Counter auditWriteFailedCounter;
    private final Counter sensitiveFieldBlockedCounter;

    public DefaultAuditLogWriter(
            AuditLogRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            MeterRegistry meterRegistry
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.fieldFilter = new AuditFieldFilter(objectMapper);
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.uuidGenerator = new UuidV7Generator(this.clock);
        this.auditWriteFailedCounter = Counter.builder(MercatoAccessDeniedHandler.AUDIT_WRITE_FAILED_METRIC)
                .description("Total number of failed audit log writes")
                .register(meterRegistry);
        this.sensitiveFieldBlockedCounter = Counter.builder(SENSITIVE_FIELD_BLOCKED_METRIC)
                .description("Total number of sensitive fields and values removed from audit logs")
                .register(meterRegistry);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public AuditLogRecord recordSuccess(AuditLogEntry entry) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException(
                    "AuditLogWriter.recordSuccess must be invoked within an active database transaction"
            );
        }
        return countingFailures(entry, AuditOutcome.SUCCESS, () -> persist(entry, AuditOutcome.SUCCESS));
    }

    private <T> T countingFailures(AuditLogEntry entry, AuditOutcome outcome, Supplier<T> write) {
        try {
            return write.get();
        } catch (RuntimeException ex) {
            auditWriteFailedCounter.increment();
            log.error(
                    "AUDIT_WRITE_FAILURE: failed to persist {} audit log (action={}, resourceId={}, correlation_id={})",
                    outcome,
                    entry != null ? LogSanitizer.sanitize(entry.action()) : "null",
                    entry != null ? LogSanitizer.sanitize(entry.resourceId()) : "null",
                    entry != null ? LogSanitizer.sanitize(entry.correlationId()) : "unknown",
                    ex
            );
            throw ex;
        }
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public AuditLogRecord recordDenied(AuditLogEntry entry) {
        return persist(entry, AuditOutcome.DENIED);
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public AuditLogRecord recordFailed(AuditLogEntry entry) {
        return countingFailures(entry, AuditOutcome.FAILED, () -> persist(entry, AuditOutcome.FAILED));
    }

    /**
     * Appends an event pulled from Keycloak inside the caller's transaction, which covers a whole page of events.
     *
     * @return {@code false} if the event is already stored
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean recordKeycloakEvent(AuditLogEntry entry, AuditOutcome outcome) {
        return countingFailures(entry, outcome, () -> {
            AuditLogRecord auditLog = toRecord(entry, outcome);
            boolean added = repository.insertIfNew(auditLog, cleanSourceEventKey(entry.sourceEventKey()));
            if (added) {
                saveClientInfo(entry, auditLog);
            }
            return added;
        });
    }

    private AuditLogRecord persist(AuditLogEntry entry, AuditOutcome outcome) {
        AuditLogRecord auditLog = toRecord(entry, outcome);
        repository.insert(auditLog, cleanSourceEventKey(entry.sourceEventKey()));
        saveClientInfo(entry, auditLog);
        return auditLog;
    }

    /** Removes sensitive data and cuts every value to what its column can hold. */
    private AuditLogRecord toRecord(AuditLogEntry entry, AuditOutcome outcome) {
        Objects.requireNonNull(entry, "entry must not be null");
        // PostgreSQL keeps microseconds, so truncate here to return exactly what is stored.
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);

        List<String> blockedFields = new ArrayList<>();
        AuditTextSanitizer.Result reason = AuditTextSanitizer.sanitizeReason(entry.reason());
        blockedFields.addAll(Collections.nCopies(reason.redactions(), "reason"));
        AuditTextSanitizer.Result resourceId =
                AuditTextSanitizer.redactTokens(AuditTextSanitizer.stripControlCharacters(entry.resourceId()));
        blockedFields.addAll(Collections.nCopies(resourceId.redactions(), "resource_id"));
        String resourceType = sanitizeRequired(entry.resourceType(), MAX_RESOURCE_TYPE_LENGTH, "unknown");
        AuditLogRecord auditLog = new AuditLogRecord(
                uuidGenerator.generate(),
                sanitizeRequired(entry.actorId(), MAX_ACTOR_ID_LENGTH, "unknown"),
                sanitizeRequired(entry.actorRole(), MAX_ACTOR_ROLE_LENGTH, "NONE"),
                sanitizeRequired(entry.actorRealm(), MAX_ACTOR_REALM_LENGTH, "unknown"),
                sanitizeRequired(entry.action(), MAX_ACTION_LENGTH, "UNKNOWN"),
                resourceType,
                sanitizeRequired(resourceId.text(), MAX_RESOURCE_ID_LENGTH, "unknown"),
                outcome,
                fieldFilter.filterState(resourceType, entry.beforeState(), blockedFields),
                fieldFilter.filterState(resourceType, entry.afterState(), blockedFields),
                truncateReason(reason.text()),
                fieldFilter.filterMetadata(entry.metadata(), blockedFields),
                sanitizeRequired(entry.correlationId(), MAX_CORRELATION_ID_LENGTH, "req_unknown"),
                sanitizeNullable(entry.traceId(), MAX_TRACE_ID_LENGTH),
                entry.source(),
                entry.occurredAt() == null ? null : entry.occurredAt().truncatedTo(ChronoUnit.MICROS),
                now
        );
        if (!blockedFields.isEmpty()) {
            sensitiveFieldBlockedCounter.increment(blockedFields.size());
            // Field names only: the values are what must not leak.
            log.error(
                    "AUDIT_SENSITIVE_FIELD_BLOCKED: removed sensitive data in fields {} from audit log (action={}, correlation_id={})",
                    blockedFields.stream().map(LogSanitizer::sanitize).toList(),
                    LogSanitizer.sanitize(auditLog.action()),
                    LogSanitizer.sanitize(auditLog.correlationId())
            );
        }
        return auditLog;
    }

    private void saveClientInfo(AuditLogEntry entry, AuditLogRecord auditLog) {
        String ipAddress = entry.ipAddress();
        String userAgent = entry.userAgent();
        // Only for our own actions: a Keycloak event never belongs to the request being handled.
        if (entry.source() == AuditSource.MERCATO
                && RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            HttpServletRequest request = attributes.getRequest();
            ipAddress = ipAddress != null ? ipAddress : request.getRemoteAddr();
            userAgent = userAgent != null ? userAgent : request.getHeader(HttpHeaders.USER_AGENT);
        }
        ipAddress = sanitizeIpAddress(ipAddress);
        userAgent = sanitizeUserAgent(userAgent);
        if (ipAddress != null || userAgent != null) {
            repository.insertClientInfo(
                    auditLog.auditId(), ipAddress, userAgent, auditLog.createdAt().plus(CLIENT_INFO_RETENTION));
        }
    }

    /** A cut-off key could match another event, so an oversized one is an error. */
    private static String cleanSourceEventKey(String sourceEventKey) {
        String cleaned = sourceEventKey == null ? null : AuditTextSanitizer.stripControlCharacters(sourceEventKey);
        if (cleaned != null && cleaned.length() > MAX_SOURCE_EVENT_KEY_LENGTH) {
            throw new IllegalArgumentException(
                    "sourceEventKey must not exceed " + MAX_SOURCE_EVENT_KEY_LENGTH + " characters");
        }
        return cleaned;
    }

    /** Drops the IPv6 zone, which only has meaning on this host. A cut-off address would be a wrong one. */
    private static String sanitizeIpAddress(String raw) {
        if (raw == null) {
            return null;
        }
        int zone = raw.indexOf('%');
        String cleaned = AuditTextSanitizer.stripControlCharacters(zone >= 0 ? raw.substring(0, zone) : raw).strip();
        return cleaned.isEmpty() || cleaned.length() > MAX_IP_ADDRESS_LENGTH ? null : cleaned;
    }

    private static String sanitizeUserAgent(String raw) {
        String cleaned = sanitizeNullable(raw, MAX_USER_AGENT_LENGTH);
        return cleaned == null || cleaned.isBlank() ? null : cleaned;
    }

    private static String sanitizeRequired(String raw, int maxLength, String fallback) {
        String cleaned = sanitizeNullable(raw, maxLength);
        return (cleaned == null || cleaned.isBlank()) ? fallback : cleaned;
    }

    private static String sanitizeNullable(String raw, int maxLength) {
        return raw == null ? null : truncate(AuditTextSanitizer.stripControlCharacters(raw), maxLength);
    }

    /** Counts code points like PostgreSQL does, so the 500 characters the API accepts always fit. */
    private static String truncateReason(String text) {
        return text == null || text.codePointCount(0, text.length()) <= MAX_REASON_LENGTH
                ? text
                : text.substring(0, text.offsetByCodePoints(0, MAX_REASON_LENGTH));
    }

    private static String truncate(String text, int maxLength) {
        if (text == null || text.length() <= maxLength) {
            return text;
        }
        int end = maxLength;
        if (Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end);
    }
}

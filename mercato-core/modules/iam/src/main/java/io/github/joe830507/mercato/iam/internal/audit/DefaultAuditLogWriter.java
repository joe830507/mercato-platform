package io.github.joe830507.mercato.iam.internal.audit;

import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogRecord;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuditOutcome;
import io.github.joe830507.mercato.iam.internal.security.LogSanitizer;
import io.github.joe830507.mercato.iam.internal.security.MercatoAccessDeniedHandler;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

/**
 * Default PostgreSQL implementation of {@link AuditLogWriter} with dual transaction semantics
 * and centralized column-length / NUL-byte sanitization matching {@code mercato_iam.audit_logs}.
 */
@Service
public class DefaultAuditLogWriter implements AuditLogWriter {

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

    private final AuditLogRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final UuidV7Generator uuidGenerator;
    private final Counter auditWriteFailedCounter;

    public DefaultAuditLogWriter(
            AuditLogRepository repository,
            ObjectMapper objectMapper,
            Clock clock,
            MeterRegistry meterRegistry
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.uuidGenerator = new UuidV7Generator(this.clock);
        this.auditWriteFailedCounter = Counter.builder(MercatoAccessDeniedHandler.AUDIT_WRITE_FAILED_METRIC)
                .description("Total number of failed audit log writes")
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
        try {
            return persist(entry, AuditOutcome.SUCCESS);
        } catch (RuntimeException ex) {
            auditWriteFailedCounter.increment();
            log.error(
                    "AUDIT_WRITE_FAILURE: failed to persist SUCCESS audit log (action={}, resourceId={}, correlation_id={})",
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

    private AuditLogRecord persist(AuditLogEntry entry, AuditOutcome outcome) {
        Objects.requireNonNull(entry, "entry must not be null");
        Instant now = clock.instant();
        UUID auditId = uuidGenerator.generate();

        String actorId = sanitizeRequired(entry.actorId(), MAX_ACTOR_ID_LENGTH, "unknown");
        String actorRole = sanitizeRequired(entry.actorRole(), MAX_ACTOR_ROLE_LENGTH, "NONE");
        String actorRealm = sanitizeRequired(entry.actorRealm(), MAX_ACTOR_REALM_LENGTH, "unknown");
        String action = sanitizeRequired(entry.action(), MAX_ACTION_LENGTH, "UNKNOWN");
        String resourceType = sanitizeRequired(entry.resourceType(), MAX_RESOURCE_TYPE_LENGTH, "unknown");
        String resourceId = sanitizeRequired(entry.resourceId(), MAX_RESOURCE_ID_LENGTH, "unknown");
        String reason = sanitizeNullable(entry.reason(), MAX_REASON_LENGTH);
        String correlationId = sanitizeRequired(entry.correlationId(), MAX_CORRELATION_ID_LENGTH, "req_unknown");
        String traceId = sanitizeNullable(entry.traceId(), MAX_TRACE_ID_LENGTH);

        String beforeJson = toJsonOrNull(entry.beforeState());
        String afterJson = toJsonOrNull(entry.afterState());
        String metadataJson = toJsonOrNull(entry.metadata());

        return repository.insert(
                auditId,
                actorId,
                actorRole,
                actorRealm,
                action,
                resourceType,
                resourceId,
                outcome,
                beforeJson,
                afterJson,
                reason,
                metadataJson,
                correlationId,
                traceId,
                now
        );
    }

    private String toJsonOrNull(Map<String, Object> value) {
        if (value == null) {
            return null;
        }
        return objectMapper.writeValueAsString(sanitizeMap(value));
    }

    private static Map<String, Object> sanitizeMap(Map<?, ?> source) {
        Map<String, Object> sanitized = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            String key = entry.getKey() == null ? "null" : stripNul(entry.getKey().toString());
            sanitized.put(key, sanitizeJsonValue(entry.getValue()));
        }
        return sanitized;
    }

    private static Object sanitizeJsonValue(Object value) {
        if (value instanceof String s) {
            return stripNul(s);
        }
        if (value instanceof Map<?, ?> map) {
            return sanitizeMap(map);
        }
        if (value instanceof List<?> list) {
            List<Object> sanitizedList = new ArrayList<>(list.size());
            for (Object item : list) {
                sanitizedList.add(sanitizeJsonValue(item));
            }
            return sanitizedList;
        }
        return value;
    }

    private static String sanitizeRequired(String raw, int maxLength, String fallback) {
        String cleaned = sanitizeNullable(raw, maxLength);
        return (cleaned == null || cleaned.isBlank()) ? fallback : cleaned;
    }

    private static String sanitizeNullable(String raw, int maxLength) {
        if (raw == null) {
            return null;
        }
        String cleaned = stripNul(raw);
        if (cleaned.length() <= maxLength) {
            return cleaned;
        }
        int end = maxLength;
        if (Character.isHighSurrogate(cleaned.charAt(end - 1))) {
            end--;
        }
        return cleaned.substring(0, end);
    }

    private static String stripNul(String raw) {
        return raw.indexOf('\u0000') >= 0 ? raw.replace("\u0000", "") : raw;
    }
}

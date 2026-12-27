package io.github.joe830507.mercato.iam.internal.audit;

import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogRecord;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuditOutcome;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.ObjectMapper;

/**
 * Default PostgreSQL implementation of {@link AuditLogWriter} with dual transaction semantics.
 */
@Service
public class DefaultAuditLogWriter implements AuditLogWriter {

    private final AuditLogRepository repository;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final UuidV7Generator uuidGenerator;

    public DefaultAuditLogWriter(
            AuditLogRepository repository,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.uuidGenerator = new UuidV7Generator(this.clock);
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public AuditLogRecord recordSuccess(AuditLogEntry entry) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException(
                    "AuditLogWriter.recordSuccess must be invoked within an active database transaction"
            );
        }
        return persist(entry, AuditOutcome.SUCCESS);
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
        String beforeJson = toJsonOrNull(entry.beforeState());
        String afterJson = toJsonOrNull(entry.afterState());
        String metadataJson = toJsonOrNull(entry.metadata());

        return repository.insert(
                auditId,
                entry.actorId(),
                entry.actorRole(),
                entry.actorRealm(),
                entry.action(),
                entry.resourceType(),
                entry.resourceId(),
                outcome,
                beforeJson,
                afterJson,
                entry.reason(),
                metadataJson,
                entry.correlationId(),
                entry.traceId(),
                now
        );
    }

    private String toJsonOrNull(Map<String, Object> value) {
        if (value == null) {
            return null;
        }
        return objectMapper.writeValueAsString(value);
    }
}

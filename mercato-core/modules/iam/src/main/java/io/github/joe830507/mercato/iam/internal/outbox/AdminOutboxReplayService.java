package io.github.joe830507.mercato.iam.internal.outbox;

import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.internal.audit.AuditTextSanitizer;
import io.github.joe830507.mercato.iam.internal.security.LogSanitizer;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import io.github.joe830507.mercato.libs.outbox.OutboxReplayService;
import io.github.joe830507.mercato.libs.outbox.OutboxStatus;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Coordinates atomic outbox replay and {@code SUCCESS} audit logging inside a single PostgreSQL
 * transaction. If either step throws, both the outbox status reset and the audit insert roll back.
 */
@Service
public class AdminOutboxReplayService {

    public static final String ACTION_OUTBOX_EVENT_REPLAY = "OUTBOX_EVENT_REPLAY";
    public static final String RESOURCE_TYPE_OUTBOX_EVENT = "outbox_event";

    private static final Logger log = LoggerFactory.getLogger(AdminOutboxReplayService.class);

    private final OutboxReplayService outboxReplayService;
    private final AuditLogWriter auditLogWriter;

    public AdminOutboxReplayService(
            OutboxReplayService outboxReplayService,
            AuditLogWriter auditLogWriter
    ) {
        this.outboxReplayService = Objects.requireNonNull(outboxReplayService, "outboxReplayService must not be null");
        this.auditLogWriter = Objects.requireNonNull(auditLogWriter, "auditLogWriter must not be null");
    }

    @Transactional
    public OutboxEvent replayFailedEvent(UUID eventId, AuthenticatedActor actor, String reason) {
        Objects.requireNonNull(eventId, "eventId must not be null");
        Objects.requireNonNull(actor, "actor must not be null");

        String safeActorId = LogSanitizer.sanitize(actor.subjectId());
        // The audit log writer redacts on its own; this copy is for the application log.
        String safeReason = AuditTextSanitizer.sanitizeReason(reason).text();
        OutboxEvent replayed = outboxReplayService.replay(eventId, safeActorId, safeReason);

        AuditLogEntry auditEntry = AuditLogEntry.builder()
                .actor(actor)
                .action(ACTION_OUTBOX_EVENT_REPLAY)
                .resourceType(RESOURCE_TYPE_OUTBOX_EVENT)
                .resourceId(eventId.toString())
                .beforeState(Map.of("status", OutboxStatus.FAILED.name()))
                .afterState(Map.of("status", replayed.status().name()))
                .reason(reason)
                .metadata(Map.of(
                        "topic", replayed.topic(),
                        "eventType", replayed.eventType(),
                        "partitionKey", replayed.partitionKey()
                ))
                .build();

        auditLogWriter.recordSuccess(auditEntry);

        log.info(
                "Admin outbox replay succeeded: event_id={}, actor_id={}, correlation_id={}, reason={}",
                replayed.eventId(),
                safeActorId,
                LogSanitizer.sanitize(actor.correlationId()),
                safeReason
        );

        return replayed;
    }
}

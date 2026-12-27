package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.internal.outbox.AdminOutboxReplayService;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import io.github.joe830507.mercato.libs.outbox.OutboxEventNotFoundException;
import io.github.joe830507.mercato.libs.outbox.OutboxFailedEventQuery;
import io.github.joe830507.mercato.libs.outbox.OutboxReplayNotAllowedException;
import io.github.joe830507.mercato.libs.outbox.OutboxStatus;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Staff Admin endpoints for inspecting and manually replaying outbox events:
 * <ul>
 *     <li>{@code GET /api/v1/admin/outbox/events?status=FAILED}: accessible to {@code ADMIN} and {@code OPERATOR}.</li>
 *     <li>{@code POST /api/v1/admin/outbox/{eventId}/replay}: strictly restricted to {@code ADMIN}.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/admin/outbox")
public class AdminOutboxReplayController {

    private static final Logger log = LoggerFactory.getLogger(AdminOutboxReplayController.class);

    private final AdminOutboxReplayService adminOutboxReplayService;
    private final OutboxFailedEventQuery outboxFailedEventQuery;
    private final AuditLogWriter auditLogWriter;
    private final ActorContext actorContext;

    public AdminOutboxReplayController(
            AdminOutboxReplayService adminOutboxReplayService,
            OutboxFailedEventQuery outboxFailedEventQuery,
            AuditLogWriter auditLogWriter,
            ActorContext actorContext
    ) {
        this.adminOutboxReplayService = Objects.requireNonNull(adminOutboxReplayService, "adminOutboxReplayService must not be null");
        this.outboxFailedEventQuery = Objects.requireNonNull(outboxFailedEventQuery, "outboxFailedEventQuery must not be null");
        this.auditLogWriter = Objects.requireNonNull(auditLogWriter, "auditLogWriter must not be null");
        this.actorContext = Objects.requireNonNull(actorContext, "actorContext must not be null");
    }

    @GetMapping("/events")
    @PreAuthorize("hasAnyRole('ADMIN', 'OPERATOR')")
    public List<OutboxEventSummary> listEvents(
            @RequestParam(defaultValue = "FAILED") OutboxStatus status,
            @RequestParam(defaultValue = "50") int limit
    ) {
        return outboxFailedEventQuery.findByStatus(status, limit).stream()
                .map(event -> new OutboxEventSummary(
                        event.eventId(),
                        event.sequenceId(),
                        event.topic(),
                        event.eventType(),
                        event.aggregateType(),
                        event.aggregateId(),
                        event.partitionKey(),
                        event.status().name(),
                        event.retryCount(),
                        event.lastError(),
                        event.occurredAt(),
                        event.nextRetryAt()
                ))
                .toList();
    }

    @PostMapping("/{eventId}/replay")
    @PreAuthorize("hasRole('ADMIN')")
    public OutboxReplayResponse replay(
            @PathVariable UUID eventId,
            @RequestBody(required = false) OutboxReplayRequest request
    ) {
        AuthenticatedActor actor = actorContext.requireStaff();
        String reason = request != null ? request.reason() : null;
        try {
            OutboxEvent replayed = adminOutboxReplayService.replayFailedEvent(eventId, actor, reason);
            return new OutboxReplayResponse(
                    replayed.eventId(),
                    replayed.topic(),
                    replayed.eventType(),
                    replayed.status().name(),
                    replayed.retryCount(),
                    replayed.nextRetryAt()
            );
        } catch (OutboxReplayNotAllowedException ex) {
            recordDeniedSafely(
                    actor,
                    eventId,
                    Map.of("status", ex.getCurrentStatus().name()),
                    ex.getMessage()
            );
            throw ex;
        } catch (OutboxEventNotFoundException ex) {
            recordDeniedSafely(
                    actor,
                    eventId,
                    null,
                    ex.getMessage()
            );
            throw ex;
        }
    }

    private void recordDeniedSafely(
            AuthenticatedActor actor,
            UUID eventId,
            Map<String, Object> beforeState,
            String reason
    ) {
        try {
            AuditLogEntry deniedEntry = AuditLogEntry.builder()
                    .actor(actor)
                    .action(AdminOutboxReplayService.ACTION_OUTBOX_EVENT_REPLAY)
                    .resourceType(AdminOutboxReplayService.RESOURCE_TYPE_OUTBOX_EVENT)
                    .resourceId(eventId.toString())
                    .beforeState(beforeState)
                    .reason(reason)
                    .build();
            auditLogWriter.recordDenied(deniedEntry);
        } catch (RuntimeException auditEx) {
            log.error(
                    "AUDIT_WRITE_FAILURE: failed to persist DENIED audit log for outbox replay eventId={} (actor={}, correlationId={})",
                    eventId,
                    actor.subjectId(),
                    actor.correlationId(),
                    auditEx
            );
        }
    }

    public record OutboxReplayRequest(String reason) {
    }

    public record OutboxReplayResponse(
            UUID eventId,
            String topic,
            String eventType,
            String status,
            int retryCount,
            Instant nextRetryAt
    ) {
    }

    public record OutboxEventSummary(
            UUID eventId,
            long sequenceId,
            String topic,
            String eventType,
            String aggregateType,
            String aggregateId,
            String partitionKey,
            String status,
            int retryCount,
            String lastError,
            Instant occurredAt,
            Instant nextRetryAt
    ) {
    }
}

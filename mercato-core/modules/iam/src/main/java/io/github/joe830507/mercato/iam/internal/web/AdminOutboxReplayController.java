package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.iam.internal.outbox.AdminOutboxReplayService;
import io.github.joe830507.mercato.iam.internal.security.LogSanitizer;
import io.github.joe830507.mercato.iam.internal.security.MercatoAccessDeniedHandler;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import io.github.joe830507.mercato.libs.outbox.OutboxEventNotFoundException;
import io.github.joe830507.mercato.libs.outbox.OutboxFailedEventQuery;
import io.github.joe830507.mercato.libs.outbox.OutboxReplayNotAllowedException;
import io.github.joe830507.mercato.libs.outbox.OutboxStatus;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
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
 *     <li>{@code GET /api/v1/admin/outbox/events?status=FAILED}: requires {@code outbox:event:read}
 *         (newest-first cursor pagination, omits {@code payload}, rejects non-{@code FAILED} status with {@code 400}).</li>
 *     <li>{@code POST /api/v1/admin/outbox/{eventId}/replay}: requires {@code outbox:event:replay}.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/admin/outbox")
public class AdminOutboxReplayController {

    private static final Logger log = LoggerFactory.getLogger(AdminOutboxReplayController.class);
    private static final String CURSOR_PREFIX = "seq:";
    private static final int MAX_REASON_LENGTH = 512;

    private final AdminOutboxReplayService adminOutboxReplayService;
    private final OutboxFailedEventQuery outboxFailedEventQuery;
    private final AuditLogWriter auditLogWriter;
    private final ActorContext actorContext;
    private final Counter auditWriteFailedCounter;

    public AdminOutboxReplayController(
            AdminOutboxReplayService adminOutboxReplayService,
            OutboxFailedEventQuery outboxFailedEventQuery,
            AuditLogWriter auditLogWriter,
            ActorContext actorContext,
            MeterRegistry meterRegistry
    ) {
        this.adminOutboxReplayService = Objects.requireNonNull(adminOutboxReplayService, "adminOutboxReplayService must not be null");
        this.outboxFailedEventQuery = Objects.requireNonNull(outboxFailedEventQuery, "outboxFailedEventQuery must not be null");
        this.auditLogWriter = Objects.requireNonNull(auditLogWriter, "auditLogWriter must not be null");
        this.actorContext = Objects.requireNonNull(actorContext, "actorContext must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.auditWriteFailedCounter = Counter.builder(MercatoAccessDeniedHandler.AUDIT_WRITE_FAILED_METRIC)
                .description("Total number of failed audit log writes")
                .register(meterRegistry);
    }

    @GetMapping("/events")
    @PreAuthorize("hasAuthority('" + Permissions.OUTBOX_EVENT_READ + "')")
    public OutboxEventPageResponse listEvents(
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String cursor
    ) {
        if (!OutboxStatus.FAILED.name().equals(status)) {
            throw new IllegalArgumentException("status query parameter must be FAILED");
        }
        if (size < 1 || size > OutboxFailedEventQuery.MAX_LIMIT) {
            throw new IllegalArgumentException("size must be between 1 and " + OutboxFailedEventQuery.MAX_LIMIT);
        }
        Long beforeSequenceId = decodeCursor(cursor);

        OutboxFailedEventQuery.FailedEventPage page = outboxFailedEventQuery.findFailedEvents(beforeSequenceId, size);
        List<OutboxEventSummary> items = page.items().stream()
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

        String nextCursor = page.nextCursorSequenceId() != null
                ? encodeCursor(page.nextCursorSequenceId())
                : null;
        return new OutboxEventPageResponse(items, nextCursor, page.hasMore());
    }

    @PostMapping("/{eventId}/replay")
    @PreAuthorize("hasAuthority('" + Permissions.OUTBOX_EVENT_REPLAY + "')")
    public OutboxReplayResponse replay(
            @PathVariable UUID eventId,
            @RequestBody(required = false) OutboxReplayRequest request
    ) {
        AuthenticatedActor actor = actorContext.requireStaff();
        String reason = request != null ? request.reason() : null;
        if (reason != null) {
            if (reason.indexOf('\u0000') >= 0) {
                throw new IllegalArgumentException("reason must not contain NUL characters");
            }
            if (reason.length() > MAX_REASON_LENGTH) {
                throw new IllegalArgumentException("reason must not exceed " + MAX_REASON_LENGTH + " characters");
            }
        }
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
            auditWriteFailedCounter.increment();
            log.error(
                    "AUDIT_WRITE_FAILURE: failed to persist DENIED audit log for outbox replay eventId={} (actor={}, correlation_id={})",
                    eventId,
                    LogSanitizer.sanitize(actor.subjectId()),
                    LogSanitizer.sanitize(actor.correlationId()),
                    auditEx
            );
        }
    }

    private static String encodeCursor(long sequenceId) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((CURSOR_PREFIX + sequenceId).getBytes(StandardCharsets.UTF_8));
    }

    private static Long decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!decoded.startsWith(CURSOR_PREFIX)) {
                throw new IllegalArgumentException("Invalid cursor format");
            }
            long seq = Long.parseLong(decoded.substring(CURSOR_PREFIX.length()));
            if (seq < 1) {
                throw new IllegalArgumentException("Invalid cursor sequence");
            }
            return seq;
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid cursor", ex);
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

    public record OutboxEventPageResponse(
            List<OutboxEventSummary> items,
            String nextCursor,
            boolean hasMore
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

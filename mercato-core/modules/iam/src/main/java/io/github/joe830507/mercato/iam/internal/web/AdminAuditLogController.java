package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.api.AuditLogRecord;
import io.github.joe830507.mercato.iam.api.AuditOutcome;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.iam.internal.audit.AuditLogQuery;
import io.github.joe830507.mercato.iam.internal.audit.AuditLogRepository;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only staff endpoint for inspecting append-only audit logs, newest first with cursor pagination.
 * Requires {@code audit:log:read}.
 */
@RestController
@RequestMapping("/api/v1/admin/audit-logs")
public class AdminAuditLogController {

    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_ID_LENGTH = 128;
    private static final int MAX_RESOURCE_TYPE_LENGTH = 64;
    private static final String CURSOR_PREFIX = "at:";
    private static final char CURSOR_SEPARATOR = '|';
    /** Instants outside these years overflow PostgreSQL's timestamp range. */
    private static final Instant MIN_TIME = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant MAX_TIME = Instant.parse("9999-12-31T23:59:59Z");

    private final AuditLogRepository repository;

    public AdminAuditLogController(AuditLogRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
    }

    @GetMapping
    @PreAuthorize("hasAuthority('" + Permissions.AUDIT_LOG_READ + "')")
    public AuditLogPageResponse listAuditLogs(
            @RequestParam(required = false) String actorId,
            @RequestParam(required = false) String resourceType,
            @RequestParam(required = false) String resourceId,
            @RequestParam(required = false) AuditOutcome outcome,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String cursor
    ) {
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("size must be between 1 and " + MAX_PAGE_SIZE);
        }
        AuditLogQuery query = new AuditLogQuery(
                textFilter("actorId", actorId, MAX_ID_LENGTH),
                textFilter("resourceType", resourceType, MAX_RESOURCE_TYPE_LENGTH),
                textFilter("resourceId", resourceId, MAX_ID_LENGTH),
                outcome,
                timeFilter("from", from),
                timeFilter("to", to),
                decodeCursor(cursor)
        );

        // One extra row tells whether there is a next page.
        List<AuditLogRecord> rows = repository.find(query, size + 1);
        boolean hasMore = rows.size() > size;
        List<AuditLogRecord> items = hasMore ? rows.subList(0, size) : rows;
        return new AuditLogPageResponse(items, hasMore ? encodeCursor(items.getLast()) : null, hasMore);
    }

    private static String textFilter(String name, String value, int maxLength) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if (value.length() > maxLength) {
            throw new IllegalArgumentException(name + " must not exceed " + maxLength + " characters");
        }
        if (value.indexOf('\u0000') >= 0) {
            throw new IllegalArgumentException(name + " must not contain NUL characters");
        }
        return value;
    }

    private static Instant timeFilter(String name, Instant value) {
        if (value != null && (value.isBefore(MIN_TIME) || value.isAfter(MAX_TIME))) {
            throw new IllegalArgumentException(name + " is out of range");
        }
        return value;
    }

    /** Instant's text form keeps the microseconds; without them, rows would be skipped between pages. */
    private static String encodeCursor(AuditLogRecord last) {
        Instant eventTime = last.occurredAt() != null ? last.occurredAt() : last.createdAt();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                (CURSOR_PREFIX + eventTime + CURSOR_SEPARATOR + last.auditId()).getBytes(StandardCharsets.UTF_8));
    }

    private static AuditLogQuery.Position decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            int separator = decoded.indexOf(CURSOR_SEPARATOR);
            if (!decoded.startsWith(CURSOR_PREFIX) || separator < 0) {
                throw new IllegalArgumentException("Invalid cursor format");
            }
            return new AuditLogQuery.Position(
                    timeFilter("cursor", Instant.parse(decoded.substring(CURSOR_PREFIX.length(), separator))),
                    UUID.fromString(decoded.substring(separator + 1))
            );
        } catch (IllegalArgumentException | DateTimeException ex) {
            throw new IllegalArgumentException("Invalid cursor", ex);
        }
    }

    public record AuditLogPageResponse(
            List<AuditLogRecord> items,
            String nextCursor,
            boolean hasMore
    ) {
    }
}

package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.api.AuditLogRecord;
import io.github.joe830507.mercato.iam.api.AuditOutcome;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.iam.internal.audit.AuditLogRepository;
import java.util.List;
import java.util.Objects;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only staff endpoint for inspecting append-only audit logs.
 * Requires {@code audit:log:read}.
 */
@RestController
@RequestMapping("/api/v1/admin/audit-logs")
public class AdminAuditLogController {

    private static final int MAX_PAGE_SIZE = 100;

    private final AuditLogRepository repository;

    public AdminAuditLogController(AuditLogRepository repository) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
    }

    @GetMapping
    @PreAuthorize("hasAuthority('" + Permissions.AUDIT_LOG_READ + "')")
    public List<AuditLogRecord> listAuditLogs(
            @RequestParam(required = false) String actorId,
            @RequestParam(required = false) String resourceType,
            @RequestParam(required = false) String resourceId,
            @RequestParam(required = false) AuditOutcome outcome,
            @RequestParam(defaultValue = "20") int size
    ) {
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("size must be between 1 and " + MAX_PAGE_SIZE);
        }
        return repository.findRecent(actorId, resourceType, resourceId, outcome, size);
    }
}

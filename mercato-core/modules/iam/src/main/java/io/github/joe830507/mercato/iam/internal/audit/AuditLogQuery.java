package io.github.joe830507.mercato.iam.internal.audit;

import io.github.joe830507.mercato.iam.api.AuditOutcome;
import java.time.Instant;
import java.util.UUID;

/**
 * Filters and position of one audit log page. Null fields do not filter.
 *
 * @param from  earliest event time, inclusive
 * @param to    latest event time, exclusive
 * @param after last row of the previous page; null for the first page
 */
public record AuditLogQuery(
        String actorId,
        String resourceType,
        String resourceId,
        AuditOutcome outcome,
        Instant from,
        Instant to,
        Position after
) {

    /**
     * Sort position of a row. {@code eventTime} is {@code occurred_at}, or {@code created_at} without one.
     */
    public record Position(Instant eventTime, UUID auditId) {
    }
}

package io.github.joe830507.mercato.iam.api;

/**
 * Public append-only audit logging contract exposed by the IAM module.
 *
 * <p>Dual transaction semantics:
 * <ul>
 *     <li>{@link #recordSuccess(AuditLogEntry)} requires an active caller transaction
 *         ({@code Propagation.MANDATORY}) so the business mutation and its success audit row
 *         commit or roll back atomically.</li>
 *     <li>{@link #recordDenied(AuditLogEntry)} executes in an independent transaction
 *         ({@code Propagation.REQUIRES_NEW}) so denied attempts survive HTTP 403 responses
 *         or caller transaction rollbacks.</li>
 *     <li>{@link #recordFailed(AuditLogEntry)} also uses an independent transaction, for actions that
 *         were allowed but did not succeed.</li>
 * </ul>
 *
 * <p>Only allowlisted fields of the before and after states are stored, and fields named like a
 * credential are dropped everywhere. Recognizable credentials in {@code reason}, and tokens in {@code resourceId}
 * and metadata text, are replaced by {@code [REDACTED]}. The rest of the row is still written.
 */
public interface AuditLogWriter {

    /**
     * Appends a {@link AuditOutcome#SUCCESS} audit row inside the caller's active transaction.
     */
    AuditLogRecord recordSuccess(AuditLogEntry entry);

    /**
     * Appends a {@link AuditOutcome#DENIED} audit row in an independent transaction.
     */
    AuditLogRecord recordDenied(AuditLogEntry entry);

    /**
     * Appends a {@link AuditOutcome#FAILED} audit row in an independent transaction. Counts a failed write, so
     * callers need not.
     *
     * <p>Do not call this until every running instance can read {@code FAILED}: older versions fail on
     * such rows, and the rows can never be deleted.
     */
    AuditLogRecord recordFailed(AuditLogEntry entry);
}

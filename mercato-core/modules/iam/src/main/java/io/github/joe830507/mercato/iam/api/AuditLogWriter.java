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
 * </ul>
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
}

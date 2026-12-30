package io.github.joe830507.mercato.iam.api;

/**
 * Outcome of an audited action.
 */
public enum AuditOutcome {
    SUCCESS,
    /** The caller was refused. */
    DENIED,
    /** The action was allowed but did not succeed, such as a failed login. */
    FAILED
}

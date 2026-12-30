package io.github.joe830507.mercato.iam.internal.account;

/** Values of {@code accounts.status}. */
public enum AccountStatus {
    ACTIVE,
    /** Buyers only. */
    SUSPENDED,
    /** Staff only. */
    DISABLED,
    /** Buyers only, final. */
    DEACTIVATED
}

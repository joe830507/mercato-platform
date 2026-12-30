package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakSyncRequests.Action;

/** What an administrator can have the sync worker do for an active account without changing it. */
public enum SyncOperation {

    /** The worker sends nothing if the password and TOTP are already set up. */
    RESEND_SETUP_EMAIL(Permissions.IAM_ACCOUNT_CREATE, "SETUP_EMAIL_RESEND", Action.SEND_SETUP_EMAIL, true),
    /** Lifts a brute force lockout. */
    UNLOCK(Permissions.IAM_ACCOUNT_UNLOCK, "ACCOUNT_UNLOCK", Action.UNLOCK, false);

    final String permission;
    final String auditAction;
    final Action action;
    final boolean staffOnly;

    SyncOperation(String permission, String auditAction, Action action, boolean staffOnly) {
        this.permission = permission;
        this.auditAction = auditAction;
        this.action = action;
        this.staffOnly = staffOnly;
    }
}

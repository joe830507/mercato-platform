package io.github.joe830507.mercato.iam.internal.account;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.Permissions;

/** The status changes an administrator can make. Any other transition is rejected. */
public enum StatusChange {

    DISABLE(ActorRealm.STAFF, AccountStatus.ACTIVE, AccountStatus.DISABLED,
            Permissions.IAM_ACCOUNT_DISABLE, "ACCOUNT_DISABLE"),
    ENABLE(ActorRealm.STAFF, AccountStatus.DISABLED, AccountStatus.ACTIVE,
            Permissions.IAM_ACCOUNT_DISABLE, "ACCOUNT_ENABLE"),
    SUSPEND(ActorRealm.BUYER, AccountStatus.ACTIVE, AccountStatus.SUSPENDED,
            Permissions.IAM_ACCOUNT_SUSPEND, "ACCOUNT_SUSPEND"),
    UNSUSPEND(ActorRealm.BUYER, AccountStatus.SUSPENDED, AccountStatus.ACTIVE,
            Permissions.IAM_ACCOUNT_SUSPEND, "ACCOUNT_UNSUSPEND");

    final ActorRealm realm;
    final AccountStatus from;
    final AccountStatus to;
    final String permission;
    final String auditAction;

    StatusChange(ActorRealm realm, AccountStatus from, AccountStatus to, String permission, String auditAction) {
        this.realm = realm;
        this.from = from;
        this.to = to;
        this.permission = permission;
        this.auditAction = auditAction;
    }
}

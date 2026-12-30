package io.github.joe830507.mercato.iam.internal.account;

import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ACCOUNTS;
import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ROLES;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.api.MercatoRole;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The only place where admin changes take row locks, so that all of them use the same order:
 * {@code SUPER_ADMIN} role, other roles by {@code role_id}, accounts by {@code account_id}, then
 * {@code account_roles}, audit and sync tasks (section 5.1 of the IAM database design).
 *
 * <p>Whatever a change depends on must be read after the lock is held, in a separate statement. PostgreSQL would
 * otherwise show the data as it was before the wait.
 *
 * <p>From here until the transaction ends, no statement waits longer than {@value #LOCK_TIMEOUT} for a lock. Open the
 * transaction with {@link AdminChanges#inTransaction}, which turns a timeout into {@link AccountLockTimeoutException}.
 */
@Component
@Transactional(propagation = Propagation.MANDATORY)
class AccountLocks {

    static final String LOCK_TIMEOUT = "3s";

    /** An account as read under its lock. */
    record LockedAccount(String accountId, ActorRealm realm, AccountStatus status, long version) {
    }

    /** @param account empty if it does not exist */
    record StaffLock(UUID superAdminRoleId, Optional<LockedAccount> account) {
    }

    private final DSLContext dsl;

    AccountLocks(DSLContext dsl) {
        this.dsl = dsl;
    }

    /**
     * For every change that can affect how many active {@code SUPER_ADMIN} there are. The lock on the role row
     * makes those changes run one after another.
     */
    StaffLock lockForStaffChange(String accountId) {
        return new StaffLock(lockSuperAdminRole(), lockAccount(accountId));
    }

    /** For assigning the role to the account, or withdrawing it. */
    StaffLock lockForAssignmentChange(UUID roleId, String accountId) {
        return new StaffLock(lockForRoleChange(roleId), lockAccount(accountId));
    }

    /**
     * For changing what the role permits.
     *
     * @return the id of {@code SUPER_ADMIN}
     */
    UUID lockForRoleChange(UUID roleId) {
        UUID superAdminRoleId = lockSuperAdminRole();
        dsl.select(ROLES.ROLE_ID).from(ROLES).where(ROLES.ROLE_ID.eq(roleId)).forUpdate().fetch();
        return superAdminRoleId;
    }

    /**
     * Enough on its own for adding a role or a staff account, which nobody else can lock yet. Inserting the account
     * then locks it, so a sync task may follow.
     *
     * @return the id of {@code SUPER_ADMIN}
     */
    UUID lockSuperAdminRole() {
        limitLockWaits();
        return dsl.select(ROLES.ROLE_ID)
                .from(ROLES)
                .where(ROLES.ROLE_CODE.eq(MercatoRole.ADMIN.roleCode()))
                .forUpdate()
                .fetchSingle(ROLES.ROLE_ID);
    }

    /** Buyers never count as {@code SUPER_ADMIN}, so only their own row is locked. */
    Optional<LockedAccount> lockForBuyerChange(String accountId) {
        limitLockWaits();
        return lockAccount(accountId);
    }

    /**
     * For requests that only give the sync worker something to do: ending sessions, lifting a lockout, sending the
     * setup email. They never change who is an active {@code SUPER_ADMIN}, so only the account is locked.
     */
    Optional<LockedAccount> lockForSyncRequest(String accountId) {
        limitLockWaits();
        return lockAccount(accountId);
    }

    /** {@code LOCAL} ends with the transaction, so the pooled connection keeps its own setting. */
    private void limitLockWaits() {
        dsl.execute("SET LOCAL lock_timeout = '" + LOCK_TIMEOUT + "'");
    }

    private Optional<LockedAccount> lockAccount(String accountId) {
        return dsl.select(ACCOUNTS.ACCOUNT_ID, ACCOUNTS.REALM_TYPE, ACCOUNTS.STATUS, ACCOUNTS.VERSION)
                .from(ACCOUNTS)
                .where(ACCOUNTS.ACCOUNT_ID.eq(accountId))
                .forUpdate()
                .fetchOptional(row -> new LockedAccount(
                        row.value1(), row.value2(), AccountStatus.valueOf(row.value3()), row.value4()));
    }
}

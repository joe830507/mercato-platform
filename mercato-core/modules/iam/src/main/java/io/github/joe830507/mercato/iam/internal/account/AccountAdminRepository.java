package io.github.joe830507.mercato.iam.internal.account;

import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ACCOUNTS;
import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ACCOUNT_ROLES;
import static io.github.joe830507.mercato.iam.internal.jooq.Tables.KEYCLOAK_SYNC_TASKS;
import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ROLES;
import static org.jooq.impl.DSL.coalesce;
import static org.jooq.impl.DSL.excluded;
import static org.jooq.impl.DSL.lower;
import static org.jooq.impl.DSL.row;
import static org.jooq.impl.DSL.val;

import io.github.joe830507.mercato.iam.internal.account.AccountDetail.KeycloakSync;
import io.github.joe830507.mercato.iam.internal.account.AccountDetail.RoleAssignment;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Select;
import org.springframework.stereotype.Repository;

/** What the admin API reads and writes about accounts. */
@Repository
class AccountAdminRepository {

    private static final Duration SYNC_DELAYED_AFTER = Duration.ofMinutes(2);

    private final DSLContext dsl;

    AccountAdminRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** Newest accounts first. */
    List<AccountSummary> find(AccountListQuery query, int limit) {
        return pageQuery(query, limit).fetch(row -> new AccountSummary(
                row.get(ACCOUNTS.ACCOUNT_ID),
                row.get(ACCOUNTS.REALM_TYPE),
                AccountStatus.valueOf(row.get(ACCOUNTS.STATUS)),
                row.get(ACCOUNTS.DISPLAY_NAME),
                row.get(ACCOUNTS.EMAIL),
                row.get(ACCOUNTS.CREATED_AT),
                row.get(ACCOUNTS.UPDATED_AT)));
    }

    Select<?> pageQuery(AccountListQuery query, int limit) {
        Condition condition = ACCOUNTS.REALM_TYPE.eq(query.realm());
        if (query.status() != null) {
            condition = condition.and(ACCOUNTS.STATUS.eq(query.status().name()));
        }
        if (query.email() != null) {
            // Both sides use PostgreSQL's lower(), like idx_accounts_email_lower.
            condition = condition.and(lower(ACCOUNTS.EMAIL).eq(lower(val(query.email()))));
        }
        if (query.after() != null) {
            condition = condition.and(row(ACCOUNTS.CREATED_AT, ACCOUNTS.ACCOUNT_ID)
                    .lt(query.after().createdAt(), query.after().accountId()));
        }
        return dsl.select(ACCOUNTS.ACCOUNT_ID, ACCOUNTS.REALM_TYPE, ACCOUNTS.STATUS, ACCOUNTS.DISPLAY_NAME,
                        ACCOUNTS.EMAIL, ACCOUNTS.CREATED_AT, ACCOUNTS.UPDATED_AT)
                .from(ACCOUNTS)
                .where(condition)
                .orderBy(ACCOUNTS.CREATED_AT.desc(), ACCOUNTS.ACCOUNT_ID.desc())
                .limit(limit);
    }

    Optional<AccountDetail> findDetail(String accountId, Instant now) {
        return dsl.select(ACCOUNTS.asterisk(), KEYCLOAK_SYNC_TASKS.PENDING_SINCE)
                .from(ACCOUNTS)
                .leftJoin(KEYCLOAK_SYNC_TASKS).on(KEYCLOAK_SYNC_TASKS.ACCOUNT_ID.eq(ACCOUNTS.ACCOUNT_ID))
                .where(ACCOUNTS.ACCOUNT_ID.eq(accountId))
                .fetchOptional(row -> new AccountDetail(
                        row.get(ACCOUNTS.ACCOUNT_ID),
                        row.get(ACCOUNTS.REALM_TYPE),
                        AccountStatus.valueOf(row.get(ACCOUNTS.STATUS)),
                        row.get(ACCOUNTS.DISPLAY_NAME),
                        row.get(ACCOUNTS.EMAIL),
                        row.get(ACCOUNTS.CREATED_AT),
                        row.get(ACCOUNTS.UPDATED_AT),
                        findRoleAssignments(accountId),
                        row.get(ACCOUNTS.VERSION),
                        keycloakSync(row.get(KEYCLOAK_SYNC_TASKS.PENDING_SINCE), now),
                        null));
    }

    private List<RoleAssignment> findRoleAssignments(String accountId) {
        return dsl.select(ACCOUNT_ROLES.ASSIGNMENT_ID, ACCOUNT_ROLES.ROLE_ID, ROLES.ROLE_CODE,
                        ACCOUNT_ROLES.SCOPE_TYPE, ACCOUNT_ROLES.SCOPE_ID, ACCOUNT_ROLES.CREATED_AT)
                .from(ACCOUNT_ROLES)
                .join(ROLES).on(ROLES.ROLE_ID.eq(ACCOUNT_ROLES.ROLE_ID))
                .where(ACCOUNT_ROLES.ACCOUNT_ID.eq(accountId))
                .orderBy(ACCOUNT_ROLES.CREATED_AT, ACCOUNT_ROLES.ASSIGNMENT_ID)
                .fetch(row -> new RoleAssignment(
                        row.value1(), row.value2(), row.value3(), row.value4(), row.value5(), row.value6()));
    }

    /** {@code pending_since} is set exactly while a sync is outstanding. */
    private static KeycloakSync keycloakSync(Instant pendingSince, Instant now) {
        if (pendingSince == null) {
            return KeycloakSync.SYNCED;
        }
        return pendingSince.isBefore(now.minus(SYNC_DELAYED_AFTER)) ? KeycloakSync.DELAYED : KeycloakSync.PENDING;
    }

    boolean hasRole(String accountId, UUID roleId) {
        return dsl.fetchExists(ACCOUNT_ROLES,
                ACCOUNT_ROLES.ACCOUNT_ID.eq(accountId).and(ACCOUNT_ROLES.ROLE_ID.eq(roleId)));
    }

    /** Only reliable while the role row is locked through {@link AccountLocks}. */
    boolean hasOtherActiveHolder(UUID roleId, String accountId) {
        return dsl.fetchExists(dsl.selectOne()
                .from(ACCOUNT_ROLES)
                .join(ACCOUNTS).on(ACCOUNTS.ACCOUNT_ID.eq(ACCOUNT_ROLES.ACCOUNT_ID))
                .where(ACCOUNT_ROLES.ROLE_ID.eq(roleId),
                        ACCOUNTS.STATUS.eq(AccountStatus.ACTIVE.name()),
                        ACCOUNTS.ACCOUNT_ID.ne(accountId)));
    }

    /** The account must be locked. */
    void updateStatus(String accountId, AccountStatus status, Instant now) {
        dsl.update(ACCOUNTS)
                .set(ACCOUNTS.STATUS, status.name())
                .set(ACCOUNTS.VERSION, ACCOUNTS.VERSION.plus(1))
                .set(ACCOUNTS.UPDATED_AT, now)
                .where(ACCOUNTS.ACCOUNT_ID.eq(accountId))
                .execute();
    }

    /**
     * Asks the sync worker to bring Keycloak in line with the account and end its sessions. Belongs in the same
     * transaction as the change. Other requested actions and the worker's lease are left alone, and
     * {@code pending_since} keeps the time of the oldest unfinished request.
     */
    void requestSyncAndLogout(String accountId, Instant now) {
        var tasks = KEYCLOAK_SYNC_TASKS;
        dsl.insertInto(tasks)
                .set(tasks.ACCOUNT_ID, accountId)
                .set(tasks.REQUESTED_VERSION, 1L)
                .set(tasks.SYNCED_VERSION, 0L)
                .set(tasks.LOGOUT_REQUESTED, true)
                .set(tasks.UNLOCK_REQUESTED, false)
                .set(tasks.SETUP_EMAIL_REQUESTED, false)
                .set(tasks.ATTEMPT_COUNT, 0)
                .set(tasks.NEXT_ATTEMPT_AT, now)
                .set(tasks.PENDING_SINCE, now)
                .set(tasks.UPDATED_AT, now)
                .onConflict(tasks.ACCOUNT_ID)
                .doUpdate()
                .set(tasks.REQUESTED_VERSION, tasks.REQUESTED_VERSION.plus(1))
                .set(tasks.LOGOUT_REQUESTED, true)
                .set(tasks.ATTEMPT_COUNT, 0)
                .set(tasks.NEXT_ATTEMPT_AT, excluded(tasks.NEXT_ATTEMPT_AT))
                .set(tasks.PENDING_SINCE, coalesce(tasks.PENDING_SINCE, excluded(tasks.PENDING_SINCE)))
                .set(tasks.UPDATED_AT, excluded(tasks.UPDATED_AT))
                .execute();
    }
}

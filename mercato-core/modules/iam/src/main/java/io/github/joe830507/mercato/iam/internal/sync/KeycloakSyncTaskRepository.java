package io.github.joe830507.mercato.iam.internal.sync;

import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ACCOUNTS;
import static io.github.joe830507.mercato.iam.internal.jooq.Tables.KEYCLOAK_SYNC_TASKS;
import static org.jooq.impl.DSL.coalesce;
import static org.jooq.impl.DSL.excluded;
import static org.jooq.impl.DSL.field;
import static org.jooq.impl.DSL.min;
import static org.jooq.impl.DSL.select;
import static org.jooq.impl.DSL.val;
import static org.jooq.impl.DSL.when;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.internal.jooq.tables.KeycloakSyncTasks;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.springframework.stereotype.Repository;

/**
 * Reads and writes {@code keycloak_sync_tasks} (sections 5.3 and 5.4 of the database design). Every method is one
 * statement, so without a surrounding transaction it commits on its own and holds no lock afterwards.
 */
@Repository
class KeycloakSyncTaskRepository {

    private static final KeycloakSyncTasks TASKS = KEYCLOAK_SYNC_TASKS;

    /** The account as the database sees it now. */
    record Account(ActorRealm realm, boolean active) {
    }

    private final DSLContext dsl;
    private final Clock clock;

    KeycloakSyncTaskRepository(DSLContext dsl, Clock clock) {
        this.dsl = dsl;
        this.clock = clock;
    }

    /**
     * Asks for all sessions of the account to be ended. Other pending requests and a running lease stay as they are.
     */
    void requestLogout(String accountId) {
        Instant now = clock.instant();
        dsl.insertInto(TASKS)
                .set(TASKS.ACCOUNT_ID, accountId)
                .set(TASKS.REQUESTED_VERSION, 1L)
                .set(TASKS.SYNCED_VERSION, 0L)
                .set(TASKS.LOGOUT_REQUESTED, true)
                .set(TASKS.UNLOCK_REQUESTED, false)
                .set(TASKS.SETUP_EMAIL_REQUESTED, false)
                .set(TASKS.ATTEMPT_COUNT, 0)
                .set(TASKS.NEXT_ATTEMPT_AT, now)
                .set(TASKS.PENDING_SINCE, now)
                .set(TASKS.UPDATED_AT, now)
                .onConflict(TASKS.ACCOUNT_ID)
                .doUpdate()
                .set(TASKS.REQUESTED_VERSION, TASKS.REQUESTED_VERSION.plus(1L))
                .set(TASKS.LOGOUT_REQUESTED, true)
                .set(TASKS.ATTEMPT_COUNT, 0)
                .set(TASKS.NEXT_ATTEMPT_AT, excluded(TASKS.NEXT_ATTEMPT_AT))
                .set(TASKS.PENDING_SINCE, coalesce(TASKS.PENDING_SINCE, excluded(TASKS.PENDING_SINCE)))
                .set(TASKS.UPDATED_AT, excluded(TASKS.UPDATED_AT))
                .execute();
    }

    /**
     * Leases the task that has been due the longest, skipping rows other workers are claiming right now.
     */
    Optional<KeycloakSyncTask> claim(Duration lease) {
        Instant now = clock.instant();
        String leaseOwner = UUID.randomUUID().toString();
        return dsl.update(TASKS)
                .set(TASKS.LEASE_OWNER, leaseOwner)
                .set(TASKS.LEASE_UNTIL, now.plus(lease))
                .set(TASKS.UPDATED_AT, now)
                .where(TASKS.ACCOUNT_ID.eq(select(TASKS.ACCOUNT_ID)
                        .from(TASKS)
                        .where(TASKS.REQUESTED_VERSION.gt(TASKS.SYNCED_VERSION),
                                TASKS.NEXT_ATTEMPT_AT.le(now),
                                TASKS.LEASE_UNTIL.isNull().or(TASKS.LEASE_UNTIL.le(now)))
                        .orderBy(TASKS.NEXT_ATTEMPT_AT)
                        .limit(1)
                        .forUpdate()
                        .skipLocked()))
                .returning()
                .fetchOptional(row -> new KeycloakSyncTask(
                        row.getAccountId(),
                        row.getRequestedVersion(),
                        row.getLogoutRequested(),
                        row.getUnlockRequested(),
                        row.getSetupEmailRequested(),
                        row.getAttemptCount(),
                        leaseOwner));
    }

    Account findAccount(String accountId) {
        return dsl.select(ACCOUNTS.REALM_TYPE, ACCOUNTS.STATUS)
                .from(ACCOUNTS)
                .where(ACCOUNTS.ACCOUNT_ID.eq(accountId))
                .fetchSingle(row -> new Account(row.value1(), "ACTIVE".equals(row.value2())));
    }

    /**
     * Marks the claimed version as synced and releases the lease. Requests that arrived in the meantime stay pending.
     *
     * @param keepSetupEmail keeps the setup email request of a disabled account, which cannot receive it now, for
     *                       the sync that follows once the account is enabled again
     * @return {@code false} if another worker has taken over the task
     */
    boolean complete(KeycloakSyncTask task, boolean keepSetupEmail) {
        Condition changedSince = TASKS.REQUESTED_VERSION.gt(task.version());
        return dsl.update(TASKS)
                .set(TASKS.SYNCED_VERSION, task.version())
                .set(TASKS.LOGOUT_REQUESTED, field(TASKS.LOGOUT_REQUESTED.isTrue().and(changedSince)))
                .set(TASKS.UNLOCK_REQUESTED, field(TASKS.UNLOCK_REQUESTED.isTrue().and(changedSince)))
                .set(TASKS.SETUP_EMAIL_REQUESTED, field(TASKS.SETUP_EMAIL_REQUESTED.isTrue()
                        .and(changedSince.or(val(keepSetupEmail).isTrue()))))
                .set(TASKS.PENDING_SINCE, when(changedSince, TASKS.PENDING_SINCE))
                .set(TASKS.ATTEMPT_COUNT, 0)
                .setNull(TASKS.LAST_ERROR)
                .setNull(TASKS.LEASE_OWNER)
                .setNull(TASKS.LEASE_UNTIL)
                .set(TASKS.UPDATED_AT, clock.instant())
                .where(heldBy(task))
                .execute() == 1;
    }

    /**
     * Releases the lease and schedules the next attempt. A request that arrived in the meantime has already reset
     * the attempts and is due at once, so its schedule is kept.
     *
     * @return {@code false} if another worker has taken over the task
     */
    boolean fail(KeycloakSyncTask task, Duration delay, String error) {
        Instant now = clock.instant();
        Condition changedSince = TASKS.REQUESTED_VERSION.gt(task.version());
        return dsl.update(TASKS)
                .set(TASKS.ATTEMPT_COUNT, when(changedSince, TASKS.ATTEMPT_COUNT).otherwise(TASKS.ATTEMPT_COUNT.plus(1)))
                .set(TASKS.NEXT_ATTEMPT_AT, when(changedSince, TASKS.NEXT_ATTEMPT_AT).otherwise(now.plus(delay)))
                .set(TASKS.LAST_ERROR, error)
                .setNull(TASKS.LEASE_OWNER)
                .setNull(TASKS.LEASE_UNTIL)
                .set(TASKS.UPDATED_AT, now)
                .where(heldBy(task))
                .execute() == 1;
    }

    /**
     * Requests another sync after the lease was lost: our late calls may have overwritten the new owner's result.
     */
    void requestResync(String accountId) {
        Instant now = clock.instant();
        dsl.update(TASKS)
                .set(TASKS.REQUESTED_VERSION, TASKS.REQUESTED_VERSION.plus(1L))
                .set(TASKS.PENDING_SINCE, coalesce(TASKS.PENDING_SINCE, val(now, TASKS.PENDING_SINCE)))
                .set(TASKS.UPDATED_AT, now)
                .where(TASKS.ACCOUNT_ID.eq(accountId))
                .execute();
    }

    /** Since when the oldest unfinished task has been waiting; empty if every task is done. */
    Optional<Instant> oldestPendingSince() {
        Field<Instant> oldest = min(TASKS.PENDING_SINCE);
        return Optional.ofNullable(dsl.select(oldest)
                .from(TASKS)
                .where(TASKS.REQUESTED_VERSION.gt(TASKS.SYNCED_VERSION))
                .fetchSingle(oldest));
    }

    private static Condition heldBy(KeycloakSyncTask task) {
        return TASKS.ACCOUNT_ID.eq(task.accountId()).and(TASKS.LEASE_OWNER.eq(task.leaseOwner()));
    }
}

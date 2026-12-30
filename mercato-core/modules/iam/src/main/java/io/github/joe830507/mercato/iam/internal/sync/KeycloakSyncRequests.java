package io.github.joe830507.mercato.iam.internal.sync;

import static io.github.joe830507.mercato.iam.internal.jooq.Tables.KEYCLOAK_SYNC_TASKS;
import static org.jooq.impl.DSL.coalesce;
import static org.jooq.impl.DSL.excluded;

import java.time.Instant;
import org.jooq.DSLContext;
import org.jooq.Field;
import org.springframework.stereotype.Component;

/**
 * The only place that asks the sync worker for something (section 5.3 of the IAM database design). Belongs in the
 * same transaction as the change and its audit entry.
 *
 * <p>Lock the account first, through {@code AccountLocks}. Inserting a task checks its foreign key, which waits for
 * the account row; a change that holds the account and then waits for the task would deadlock with it.
 */
@Component
public class KeycloakSyncRequests {

    /** What the worker does besides bringing the enabled state in line with the account. */
    public enum Action {
        /** Also required with every status change, or sessions from before would survive it. */
        LOGOUT(KEYCLOAK_SYNC_TASKS.LOGOUT_REQUESTED),
        UNLOCK(KEYCLOAK_SYNC_TASKS.UNLOCK_REQUESTED),
        SEND_SETUP_EMAIL(KEYCLOAK_SYNC_TASKS.SETUP_EMAIL_REQUESTED);

        private final Field<Boolean> flag;

        Action(Field<Boolean> flag) {
            this.flag = flag;
        }
    }

    private final DSLContext dsl;

    public KeycloakSyncRequests(DSLContext dsl) {
        this.dsl = dsl;
    }

    /**
     * Other requested actions and the worker's lease are left alone, and {@code pending_since} keeps the time of the
     * oldest unfinished request.
     */
    public void request(String accountId, Action action, Instant now) {
        var tasks = KEYCLOAK_SYNC_TASKS;
        dsl.insertInto(tasks)
                .set(tasks.ACCOUNT_ID, accountId)
                .set(tasks.REQUESTED_VERSION, 1L)
                .set(tasks.SYNCED_VERSION, 0L)
                .set(tasks.LOGOUT_REQUESTED, action == Action.LOGOUT)
                .set(tasks.UNLOCK_REQUESTED, action == Action.UNLOCK)
                .set(tasks.SETUP_EMAIL_REQUESTED, action == Action.SEND_SETUP_EMAIL)
                .set(tasks.ATTEMPT_COUNT, 0)
                .set(tasks.NEXT_ATTEMPT_AT, now)
                .set(tasks.PENDING_SINCE, now)
                .set(tasks.UPDATED_AT, now)
                .onConflict(tasks.ACCOUNT_ID)
                .doUpdate()
                .set(tasks.REQUESTED_VERSION, tasks.REQUESTED_VERSION.plus(1))
                .set(action.flag, true)
                .set(tasks.ATTEMPT_COUNT, 0)
                .set(tasks.NEXT_ATTEMPT_AT, excluded(tasks.NEXT_ATTEMPT_AT))
                .set(tasks.PENDING_SINCE, coalesce(tasks.PENDING_SINCE, excluded(tasks.PENDING_SINCE)))
                .set(tasks.UPDATED_AT, excluded(tasks.UPDATED_AT))
                .execute();
    }
}

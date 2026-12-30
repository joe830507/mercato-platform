package io.github.joe830507.mercato.iam.internal.sync;

import static io.github.joe830507.mercato.iam.internal.jooq.Tables.KEYCLOAK_EVENT_CURSORS;
import static org.jooq.impl.DSL.select;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.internal.jooq.tables.KeycloakEventCursors;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.springframework.stereotype.Repository;

/** How far each kind of event of each realm has been pulled (sections 3.9 and 5.6 of the database design). */
@Repository
class KeycloakEventCursorRepository {

    private static final KeycloakEventCursors CURSORS = KEYCLOAK_EVENT_CURSORS;

    /**
     * A cursor leased by this instance.
     *
     * @param pulledUntil {@code null} before the first complete pull
     */
    record Cursor(ActorRealm realm, KeycloakEventStream stream, Instant pulledUntil, String leaseOwner) {
    }

    private final DSLContext dsl;
    private final Clock clock;

    KeycloakEventCursorRepository(DSLContext dsl, Clock clock) {
        this.dsl = dsl;
        this.clock = clock;
    }

    /**
     * Leases the cursor, unless another instance is pulling or the last complete pull began less than
     * {@code interval} ago. Without a surrounding transaction it commits at once and holds no lock afterwards.
     */
    Optional<Cursor> claim(ActorRealm realm, KeycloakEventStream stream, Duration interval, Duration lease) {
        Instant now = clock.instant();
        String leaseOwner = UUID.randomUUID().toString();
        return dsl.update(CURSORS)
                .set(CURSORS.LEASE_OWNER, leaseOwner)
                .set(CURSORS.LEASE_UNTIL, now.plus(lease))
                .where(CURSORS.REALM_TYPE.eq(realm), CURSORS.STREAM.eq(select(CURSORS.STREAM)
                        .from(CURSORS)
                        .where(CURSORS.REALM_TYPE.eq(realm), CURSORS.STREAM.eq(stream.name()),
                                CURSORS.PULLED_UNTIL.isNull().or(CURSORS.PULLED_UNTIL.le(now.minus(interval))),
                                CURSORS.LEASE_UNTIL.isNull().or(CURSORS.LEASE_UNTIL.le(now)))
                        .forUpdate()
                        .skipLocked()))
                .returning()
                .fetchOptional(row -> new Cursor(realm, stream, row.getPulledUntil(), leaseOwner));
    }

    /**
     * Extends the lease. In a transaction this also keeps other instances away until it ends.
     *
     * @return {@code false} if another instance has taken over
     */
    boolean renew(Cursor cursor, Duration lease) {
        return dsl.update(CURSORS)
                .set(CURSORS.LEASE_UNTIL, clock.instant().plus(lease))
                .where(heldBy(cursor))
                .execute() == 1;
    }

    /**
     * Records a complete pull and releases the lease.
     *
     * @return {@code false} if another instance has taken over
     */
    boolean complete(Cursor cursor, Instant pulledUntil) {
        return dsl.update(CURSORS)
                .set(CURSORS.PULLED_UNTIL, pulledUntil)
                .set(CURSORS.LAST_SUCCESS_AT, clock.instant())
                .setNull(CURSORS.LEASE_OWNER)
                .setNull(CURSORS.LEASE_UNTIL)
                .where(heldBy(cursor))
                .execute() == 1;
    }

    /** Gives up the lease after a failure, so the next attempt need not wait for it to expire. */
    void release(Cursor cursor) {
        dsl.update(CURSORS)
                .setNull(CURSORS.LEASE_OWNER)
                .setNull(CURSORS.LEASE_UNTIL)
                .where(heldBy(cursor))
                .execute();
    }

    /** Empty before the first complete pull. */
    Optional<Instant> lastSuccessAt(ActorRealm realm, KeycloakEventStream stream) {
        return dsl.select(CURSORS.LAST_SUCCESS_AT)
                .from(CURSORS)
                .where(CURSORS.REALM_TYPE.eq(realm), CURSORS.STREAM.eq(stream.name()))
                .fetchOptional(CURSORS.LAST_SUCCESS_AT);
    }

    private static Condition heldBy(Cursor cursor) {
        return CURSORS.REALM_TYPE.eq(cursor.realm())
                .and(CURSORS.STREAM.eq(cursor.stream().name()))
                .and(CURSORS.LEASE_OWNER.eq(cursor.leaseOwner()));
    }
}

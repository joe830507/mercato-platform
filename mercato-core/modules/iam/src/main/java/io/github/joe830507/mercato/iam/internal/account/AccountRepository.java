package io.github.joe830507.mercato.iam.internal.account;

import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ACCOUNTS;
import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ACCOUNT_ROLES;
import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ROLES;
import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ROLE_PERMISSIONS;
import static org.jooq.impl.DSL.select;
import static org.jooq.impl.DSL.val;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

/**
 * Reads and creates {@code accounts} and {@code account_roles}.
 */
@Repository
class AccountRepository {

    static final String STATUS_ACTIVE = "ACTIVE";
    static final String STATUS_DISABLED = "DISABLED";

    private static final String SCOPE_PLATFORM = "PLATFORM";
    private static final String SCOPE_SELLER = "SELLER";

    /** Every protected request waits for this query, so a stuck database must fail it quickly. */
    private static final int AUTHORIZATION_TIMEOUT_SECONDS = 2;

    /**
     * Longest wait for bytes from the database. The query timeout above needs a server that still answers; this
     * one also works when it does not, but it breaks the connection. So it must be the longer of the two.
     */
    private static final int AUTHORIZATION_NETWORK_TIMEOUT_MILLIS = 3_000;

    private final DSLContext dsl;
    private final Clock clock;
    private final UuidV7Generator uuidGenerator;

    AccountRepository(DSLContext dsl, Clock clock) {
        this.dsl = dsl;
        this.clock = clock;
        this.uuidGenerator = new UuidV7Generator(clock);
    }

    /**
     * Empty if there is no such account in the realm. Must run on the primary database: a replica could
     * still show a withdrawn role.
     */
    Optional<AccountAuthorization> findAuthorization(String accountId, ActorRealm realm) {
        var rows = dsl.connectionResult(connection -> {
            int previousTimeout = connection.getNetworkTimeout();
            limitNetworkWait(connection);
            try {
                return DSL.using(dsl.configuration().derive(connection))
                        .select(ACCOUNTS.STATUS, ACCOUNTS.DISPLAY_NAME, ROLES.ROLE_CODE,
                                ACCOUNT_ROLES.SCOPE_TYPE, ACCOUNT_ROLES.SCOPE_ID, ROLE_PERMISSIONS.PERMISSION_CODE)
                        .from(ACCOUNTS)
                        .leftJoin(ACCOUNT_ROLES).on(ACCOUNT_ROLES.ACCOUNT_ID.eq(ACCOUNTS.ACCOUNT_ID))
                        .leftJoin(ROLES).on(ROLES.ROLE_ID.eq(ACCOUNT_ROLES.ROLE_ID))
                        .leftJoin(ROLE_PERMISSIONS).on(ROLE_PERMISSIONS.ROLE_ID.eq(ACCOUNT_ROLES.ROLE_ID))
                        .where(ACCOUNTS.ACCOUNT_ID.eq(accountId), ACCOUNTS.REALM_TYPE.eq(realm))
                        .queryTimeout(AUTHORIZATION_TIMEOUT_SECONDS)
                        .fetch();
            } finally {
                // The caller may be in a transaction, whose later statements must not keep this limit.
                if (!connection.isClosed()) {
                    connection.setNetworkTimeout(Runnable::run, previousTimeout);
                }
            }
        });
        if (rows.isEmpty()) {
            return Optional.empty();
        }

        Set<String> roleCodes = new HashSet<>();
        Set<String> permissions = new HashSet<>();
        Map<String, Set<String>> sellerPermissions = new HashMap<>();
        for (var row : rows) {
            if (row.value3() != null) {
                roleCodes.add(row.value3());
            }
            String permission = row.value6();
            if (permission == null) {
                continue;
            }
            // Permissions in any other scope are left out, so they never act as platform permissions.
            if (SCOPE_PLATFORM.equals(row.value4())) {
                permissions.add(permission);
            } else if (SCOPE_SELLER.equals(row.value4())) {
                sellerPermissions.computeIfAbsent(row.value5(), seller -> new HashSet<>()).add(permission);
            }
        }
        var first = rows.getFirst();
        return Optional.of(new AccountAuthorization(
                first.value1(), first.value2(), roleCodes, permissions, sellerPermissions));
    }

    /**
     * Makes the rest of the current transaction fail if the database stops answering. Only for requests that
     * wait for authorization; must run inside a transaction, which keeps its connection until it ends. The pool
     * then restores its own setting.
     */
    void limitNetworkWaitInTransaction() {
        dsl.connection(AccountRepository::limitNetworkWait);
    }

    private static void limitNetworkWait(Connection connection) throws SQLException {
        connection.setNetworkTimeout(Runnable::run, AUTHORIZATION_NETWORK_TIMEOUT_MILLIS);
    }

    /**
     * Returns {@code false} and changes nothing if the account id is already taken.
     */
    boolean createIfAbsent(String accountId, ActorRealm realm, String status, String displayName, String email) {
        Instant now = clock.instant();
        return dsl.insertInto(ACCOUNTS)
                .set(ACCOUNTS.ACCOUNT_ID, accountId)
                .set(ACCOUNTS.REALM_TYPE, realm)
                .set(ACCOUNTS.STATUS, status)
                .set(ACCOUNTS.DISPLAY_NAME, displayName)
                .set(ACCOUNTS.EMAIL, email)
                .set(ACCOUNTS.VERSION, 1L)
                .set(ACCOUNTS.CREATED_AT, now)
                .set(ACCOUNTS.UPDATED_AT, now)
                .onConflictDoNothing()
                .queryTimeout(AUTHORIZATION_TIMEOUT_SECONDS)
                .execute() == 1;
    }

    /**
     * Assigns a role, taking the scope type from the role itself. Returns {@code false} if the role does not
     * exist or is already assigned with the same scope.
     *
     * <p>The columns are listed by hand because {@code seller_id} is generated by PostgreSQL, which rejects any
     * statement that supplies it, even as null. jOOQ does not know that, so never insert a whole
     * {@code AccountRolesRecord} filled by {@code from(...)} or {@code newRecord(table, source)}.
     *
     * @param scopeId {@code null} for a {@code PLATFORM} role, the seller id for a {@code SELLER} role
     */
    boolean assignRole(String accountId, ActorRealm realm, String roleCode, String scopeId, String grantedBy) {
        return dsl.insertInto(ACCOUNT_ROLES,
                        ACCOUNT_ROLES.ASSIGNMENT_ID, ACCOUNT_ROLES.ACCOUNT_ID, ACCOUNT_ROLES.REALM_TYPE,
                        ACCOUNT_ROLES.ROLE_ID, ACCOUNT_ROLES.SCOPE_TYPE, ACCOUNT_ROLES.SCOPE_ID,
                        ACCOUNT_ROLES.GRANTED_BY, ACCOUNT_ROLES.CREATED_AT)
                .select(select(
                        val(uuidGenerator.generate(), ACCOUNT_ROLES.ASSIGNMENT_ID),
                        val(accountId, ACCOUNT_ROLES.ACCOUNT_ID),
                        val(realm, ACCOUNT_ROLES.REALM_TYPE),
                        ROLES.ROLE_ID,
                        ROLES.SCOPE_TYPE,
                        val(scopeId, ACCOUNT_ROLES.SCOPE_ID),
                        val(grantedBy, ACCOUNT_ROLES.GRANTED_BY),
                        val(clock.instant(), ACCOUNT_ROLES.CREATED_AT))
                        .from(ROLES)
                        .where(ROLES.ROLE_CODE.eq(roleCode)))
                .onConflictDoNothing()
                .execute() == 1;
    }

    /** Fits free text into a column, dropping the NUL characters PostgreSQL cannot store. */
    static String fit(String value, int maxCodePoints) {
        if (value == null) {
            return null;
        }
        String cleaned = value.replace("\u0000", "").strip();
        if (cleaned.isEmpty()) {
            return null;
        }
        return cleaned.codePointCount(0, cleaned.length()) <= maxCodePoints
                ? cleaned
                : cleaned.substring(0, cleaned.offsetByCodePoints(0, maxCodePoints));
    }
}

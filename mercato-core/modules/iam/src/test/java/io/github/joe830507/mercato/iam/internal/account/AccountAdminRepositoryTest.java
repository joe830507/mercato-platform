package io.github.joe830507.mercato.iam.internal.account;

import static io.github.joe830507.mercato.iam.internal.jooq.Tables.KEYCLOAK_SYNC_TASKS;
import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.internal.account.AccountDetail.KeycloakSync;
import io.github.joe830507.mercato.iam.internal.jooq.tables.records.KeycloakSyncTasksRecord;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakSyncRequests;
import io.github.joe830507.mercato.iam.internal.sync.KeycloakSyncRequests.Action;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.conf.ParamType;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Every test runs in a transaction that is rolled back. */
@Testcontainers
class AccountAdminRepositoryTest {

    private static final Instant NOW = Instant.parse("2026-12-30T00:00:00Z");

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    private Connection connection;
    private DSLContext dsl;
    private AccountAdminRepository repository;
    private KeycloakSyncRequests syncRequests;

    @BeforeAll
    static void migrate() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas("mercato_iam")
                .locations("classpath:db/migration/iam")
                .load()
                .migrate();
    }

    @BeforeEach
    void open() throws SQLException {
        connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        connection.setAutoCommit(false);
        dsl = DSL.using(connection, SQLDialect.POSTGRES);
        repository = new AccountAdminRepository(dsl);
        syncRequests = new KeycloakSyncRequests(dsl);
    }

    @AfterEach
    void rollBack() throws SQLException {
        connection.rollback();
        connection.close();
    }

    /** Pages must not lose or repeat accounts that share a time or differ by a microsecond. */
    @Test
    void pagesCoverEveryAccountOnceFromNewestToOldest() {
        create("a", "2026-01-01T00:00:00.000001Z");
        create("b", "2026-01-01T00:00:00.000002Z");
        create("c", "2026-01-01T00:00:00.000002Z");
        create("d", "2026-01-01T00:00:00.000002Z");
        create("e", "2026-01-01T00:00:00Z");

        List<String> seen = new ArrayList<>();
        AccountListQuery.Position after = null;
        List<AccountSummary> page;
        do {
            page = repository.find(new AccountListQuery(ActorRealm.BUYER, null, null, after), 2);
            page.forEach(account -> seen.add(account.accountId()));
            after = page.isEmpty() ? null
                    : new AccountListQuery.Position(page.getLast().createdAt(), page.getLast().accountId());
        } while (!page.isEmpty());

        assertThat(seen).containsExactly("d", "c", "b", "a", "e");
    }

    @Test
    void listQueriesUseTheirIndexesOnALargeTable() {
        dsl.execute("""
                INSERT INTO mercato_iam.accounts
                    (account_id, realm_type, status, display_name, email, version, created_at, updated_at)
                SELECT 'acc-' || lpad(n::text, 7, '0'),
                       CASE WHEN n % 100 = 0 THEN 'STAFF' ELSE 'BUYER' END,
                       CASE WHEN n % 50 <> 1 THEN 'ACTIVE' ELSE 'SUSPENDED' END,
                       'Name ' || n, 'User' || n || '@Example.test', 1,
                       timestamptz '2026-01-01' + n * interval '1 minute', now()
                FROM generate_series(1, 200000) n
                """);
        dsl.execute("UPDATE mercato_iam.accounts SET status = 'DISABLED' WHERE realm_type = 'STAFF' AND account_id LIKE '%000'");
        dsl.execute("ANALYZE mercato_iam.accounts");
        var middle = new AccountListQuery.Position(Instant.parse("2026-03-10T00:00:00Z"), "acc-0097920");

        for (ActorRealm realm : ActorRealm.values()) {
            AccountStatus blocked = realm == ActorRealm.BUYER ? AccountStatus.SUSPENDED : AccountStatus.DISABLED;
            assertThat(plan(realm, null, null, null))
                    .contains("idx_accounts_realm_created").doesNotContain("Sort", "Seq Scan", "Rows Removed");
            assertThat(plan(realm, null, null, middle))
                    .contains("idx_accounts_realm_created", "ROW(created_at")
                    .doesNotContain("Sort", "Seq Scan", "Rows Removed");
            assertThat(plan(realm, blocked, null, null))
                    .contains("idx_accounts_list").doesNotContain("Sort", "Seq Scan", "Rows Removed");
            assertThat(plan(realm, blocked, null, middle))
                    .contains("idx_accounts_list", "ROW(created_at")
                    .doesNotContain("Sort", "Seq Scan", "Rows Removed");
            // Nearly every account is active, so PostgreSQL may as well walk the other index and skip a few rows.
            assertThat(plan(realm, AccountStatus.ACTIVE, null, null))
                    .contains("Index Scan using idx_accounts_").doesNotContain("Sort", "Seq Scan");
            assertThat(plan(realm, AccountStatus.ACTIVE, null, middle))
                    .contains("Index Scan using idx_accounts_", "ROW(created_at").doesNotContain("Sort", "Seq Scan");
        }
        assertThat(plan(ActorRealm.BUYER, null, "user77777@example.TEST", null))
                .contains("idx_accounts_email_lower").doesNotContain("Seq Scan", "Rows Removed");
        assertThat(plan(ActorRealm.BUYER, AccountStatus.ACTIVE, "user77777@example.TEST", middle))
                .contains("idx_accounts_email_lower").doesNotContain("Seq Scan", "Rows Removed");
        assertThat(repository.find(new AccountListQuery(ActorRealm.BUYER, null, "user77777@example.TEST", null), 21))
                .extracting(AccountSummary::accountId).containsExactly("acc-0077777");
    }

    @Test
    void repeatedSyncRequestKeepsEverythingTheWorkerStillNeeds() {
        create("a", "2026-01-01T00:00:00Z");
        syncRequests.request("a", Action.LOGOUT, NOW);
        assertThat(task()).satisfies(task -> {
            assertThat(task.getRequestedVersion()).isEqualTo(1);
            assertThat(task.getSyncedVersion()).isZero();
            assertThat(task.getLogoutRequested()).isTrue();
            assertThat(task.getPendingSince()).isEqualTo(NOW);
            assertThat(task.getNextAttemptAt()).isEqualTo(NOW);
        });

        Instant lease = NOW.plusSeconds(60);
        dsl.update(KEYCLOAK_SYNC_TASKS)
                .set(KEYCLOAK_SYNC_TASKS.SETUP_EMAIL_REQUESTED, true)
                .set(KEYCLOAK_SYNC_TASKS.LOGOUT_REQUESTED, false)
                .set(KEYCLOAK_SYNC_TASKS.ATTEMPT_COUNT, 7)
                .set(KEYCLOAK_SYNC_TASKS.NEXT_ATTEMPT_AT, lease)
                .set(KEYCLOAK_SYNC_TASKS.LEASE_OWNER, "worker")
                .set(KEYCLOAK_SYNC_TASKS.LEASE_UNTIL, lease)
                .execute();
        Instant later = NOW.plusSeconds(10);
        syncRequests.request("a", Action.LOGOUT, later);
        assertThat(task()).satisfies(task -> {
            assertThat(task.getRequestedVersion()).isEqualTo(2);
            assertThat(task.getLogoutRequested()).isTrue();
            assertThat(task.getSetupEmailRequested()).isTrue();
            assertThat(task.getAttemptCount()).isZero();
            assertThat(task.getNextAttemptAt()).isEqualTo(later);
            assertThat(task.getPendingSince()).as("still waiting since the first request").isEqualTo(NOW);
            assertThat(task.getLeaseOwner()).isEqualTo("worker");
            assertThat(task.getLeaseUntil()).isEqualTo(lease);
        });

        dsl.execute("UPDATE mercato_iam.keycloak_sync_tasks SET synced_version = requested_version, pending_since = NULL");
        syncRequests.request("a", Action.LOGOUT, later);
        assertThat(task().getPendingSince()).as("a finished task starts waiting again").isEqualTo(later);
    }

    @Test
    void syncIsDelayedAfterTwoMinutes() {
        create("a", "2026-01-01T00:00:00Z");
        assertThat(sync(NOW)).isEqualTo(KeycloakSync.SYNCED);
        syncRequests.request("a", Action.LOGOUT, NOW);
        assertThat(sync(NOW.plusSeconds(120))).isEqualTo(KeycloakSync.PENDING);
        assertThat(sync(NOW.plusSeconds(121))).isEqualTo(KeycloakSync.DELAYED);
    }

    private KeycloakSync sync(Instant now) {
        return repository.findDetail("a", now).orElseThrow().keycloakSync();
    }

    private KeycloakSyncTasksRecord task() {
        return dsl.selectFrom(KEYCLOAK_SYNC_TASKS).fetchSingle();
    }

    private void create(String accountId, String createdAt) {
        dsl.execute("""
                INSERT INTO mercato_iam.accounts (account_id, realm_type, status, version, created_at, updated_at)
                VALUES (?, 'BUYER', 'ACTIVE', 1, ?::timestamptz, now())
                """, accountId, createdAt);
    }

    private String plan(ActorRealm realm, AccountStatus status, String email, AccountListQuery.Position after) {
        String sql = repository.pageQuery(new AccountListQuery(realm, status, email, after), 21)
                .getSQL(ParamType.INLINED);
        String plan = String.join("\n", dsl.fetch("EXPLAIN (ANALYZE, BUFFERS) " + sql).getValues(0, String.class));
        return plan;
    }
}

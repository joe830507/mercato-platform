package io.github.joe830507.mercato.iam.internal.account;

import static io.github.joe830507.mercato.iam.internal.jooq.Tables.ACCOUNT_ROLES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.internal.jooq.tables.records.AccountRolesRecord;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.exception.DataAccessException;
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
class AccountRepositoryTest {

    private static final String SELLER = "sel_self_operated";

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    private final Clock clock = Clock.fixed(Instant.parse("2026-12-30T00:00:00Z"), ZoneOffset.UTC);
    private Connection connection;
    private DSLContext dsl;
    private AccountRepository accounts;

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
        accounts = new AccountRepository(dsl, clock);
        dsl.execute("""
                INSERT INTO mercato_iam.roles
                    (role_id, role_code, realm_type, scope_type, display_name, is_system, allows_reserved, version, created_at, updated_at)
                VALUES (gen_random_uuid(), 'SELLER_OWNER', 'BUYER', 'SELLER', 'Seller', FALSE, FALSE, 1, now(), now())
                """);
        dsl.execute("""
                INSERT INTO mercato_iam.role_permissions (role_id, permission_code, allows_reserved, is_reserved, created_at)
                SELECT role_id, 'catalog:product:write', FALSE, FALSE, now()
                FROM mercato_iam.roles WHERE role_code = 'SELLER_OWNER'
                """);
        accounts.createIfAbsent("buyer-1", ActorRealm.BUYER, "ACTIVE", null, null);
    }

    @AfterEach
    void rollBack() throws SQLException {
        connection.rollback();
        connection.close();
    }

    @Test
    void lookupLeavesTheNetworkTimeoutOfTheTransactionUnchanged() throws SQLException {
        connection.setNetworkTimeout(Runnable::run, 60_000);

        assertThat(accounts.findAuthorization("buyer-1", ActorRealm.BUYER)).isPresent();

        assertThat(connection.getNetworkTimeout()).isEqualTo(60_000);
    }

    @Test
    void platformRoleIsAssignedWithoutASeller() {
        assertThat(accounts.assignRole("buyer-1", ActorRealm.BUYER, "BUYER", null, "SYSTEM")).isTrue();

        AccountRolesRecord row = dsl.selectFrom(ACCOUNT_ROLES).fetchSingle();
        assertThat(row.getScopeType()).isEqualTo("PLATFORM");
        assertThat(row.getScopeId()).isNull();
        assertThat(row.getSellerId()).isNull();
        assertThat(row.getGrantedBy()).isEqualTo("SYSTEM");
        assertThat(row.getCreatedAt()).isEqualTo(clock.instant());
    }

    @Test
    void databaseFillsInTheSellerOfASellerRole() {
        assertThat(accounts.assignRole("buyer-1", ActorRealm.BUYER, "SELLER_OWNER", SELLER, "SYSTEM")).isTrue();

        assertThat(dsl.selectFrom(ACCOUNT_ROLES).fetchSingle().getSellerId()).isEqualTo(SELLER);
        AccountAuthorization account = accounts.findAuthorization("buyer-1", ActorRealm.BUYER).orElseThrow();
        assertThat(account.permissions()).isEmpty();
        assertThat(account.sellerPermissions()).isEqualTo(Map.of(SELLER, Set.of("catalog:product:write")));
    }

    @Test
    void repeatedAssignmentAndUnknownRoleChangeNothing() {
        accounts.assignRole("buyer-1", ActorRealm.BUYER, "BUYER", null, "SYSTEM");

        assertThat(accounts.assignRole("buyer-1", ActorRealm.BUYER, "BUYER", null, "SYSTEM")).isFalse();
        assertThat(accounts.assignRole("buyer-1", ActorRealm.BUYER, "NO_SUCH_ROLE", null, "SYSTEM")).isFalse();
        assertThat(dsl.fetchCount(ACCOUNT_ROLES)).isEqualTo(1);
    }

    /** Shows why {@code assignRole} lists its columns: a record filled from an object also writes seller_id. */
    @Test
    void insertingAWholeRecordIsRejectedBecauseItIncludesTheGeneratedColumn() {
        accounts.assignRole("buyer-1", ActorRealm.BUYER, "SELLER_OWNER", SELLER, "SYSTEM");
        AccountRolesRecord source = dsl.selectFrom(ACCOUNT_ROLES).fetchSingle();
        dsl.deleteFrom(ACCOUNT_ROLES).execute();

        AccountRolesRecord copy = dsl.newRecord(ACCOUNT_ROLES, source.intoMap());
        copy.setAssignmentId(UUID.randomUUID());

        assertThatThrownBy(copy::insert)
                .isInstanceOf(DataAccessException.class)
                .hasMessageContaining("seller_id");
    }

    @Test
    void accountIsOnlyFoundInItsOwnRealmAndIsNeverOverwritten() {
        assertThat(accounts.findAuthorization("buyer-1", ActorRealm.STAFF)).isEmpty();
        assertThat(accounts.createIfAbsent("buyer-1", ActorRealm.STAFF, "ACTIVE", null, null)).isFalse();
        assertThat(accounts.findAuthorization("buyer-1", ActorRealm.BUYER).orElseThrow().roleCodes()).isEmpty();
    }

    @Test
    void textIsCutByCodePointAndNulIsDropped() {
        assertThat(AccountRepository.fit("a\u0000\uD83D\uDE00b", 2)).isEqualTo("a\uD83D\uDE00");
        assertThat(AccountRepository.fit(" \u0000 ", 2)).isNull();
        assertThat(AccountRepository.fit(null, 2)).isNull();
    }
}

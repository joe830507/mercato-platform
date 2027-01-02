package io.github.joe830507.mercato.iam.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Every rejection listed in docs/design/iam.md section 4.2, plus the IAM seeds and the upgrade from V2.
 * Each test runs in a transaction that is rolled back.
 */
class IamSchemaMigrationTest {

    private static final String T0 = "'2026-01-01T00:00:00Z'";
    private static final String BUYER_ID = "buyer-1";
    private static final String STAFF_ID = "staff-1";

    private static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    static {
        POSTGRES.start();
        flyway(POSTGRES.getJdbcUrl(), "latest").migrate();
    }

    private Connection connection;
    private JdbcTemplate jdbc;

    @BeforeEach
    void beginTransaction() throws SQLException {
        connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        connection.setAutoCommit(false);
        jdbc = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
        insertAccount(BUYER_ID, "BUYER", "ACTIVE");
        insertAccount(STAFF_ID, "STAFF", "ACTIVE");
    }

    @AfterEach
    void rollBack() throws SQLException {
        connection.rollback();
        connection.close();
    }

    // accounts

    @Test
    void rejectsDuplicateAccount() {
        assertRejectedBy("pk_accounts", () -> insertAccount(BUYER_ID, "STAFF", "ACTIVE"));
    }

    @Test
    void rejectsAccountWithUnknownRealm() {
        assertRejectedBy("chk_accounts_realm_type", () -> insertAccount("a", "PARTNER", "ACTIVE"));
    }

    @Test
    void rejectsSuspendedStaff() {
        assertRejectedBy("chk_accounts_status_realm", () -> insertAccount("a", "STAFF", "SUSPENDED"));
    }

    @Test
    void rejectsDeactivatedStaff() {
        assertRejectedBy("chk_accounts_status_realm", () -> insertAccount("a", "STAFF", "DEACTIVATED"));
    }

    @Test
    void rejectsDisabledBuyer() {
        assertRejectedBy("chk_accounts_status_realm", () -> insertAccount("a", "BUYER", "DISABLED"));
    }

    @Test
    void rejectsUnknownAccountStatus() {
        assertRejectedBy("chk_accounts_status_realm", () -> insertAccount("a", "BUYER", "DELETED"));
    }

    @Test
    void rejectsAnonymizedAccountThatIsNotDeactivated() {
        assertRejectedBy("chk_accounts_anonymized_at", () -> jdbc.update(
                "UPDATE mercato_iam.accounts SET anonymized_at = now() WHERE account_id = ?", BUYER_ID));
    }

    @Test
    void rejectsAccountVersionBelowOne() {
        assertRejectedBy("chk_accounts_version", () -> jdbc.update(
                "UPDATE mercato_iam.accounts SET version = 0 WHERE account_id = ?", BUYER_ID));
    }

    @Test
    void acceptsEveryValidStatusAndSharedEmail() {
        insertAccount("a", "BUYER", "SUSPENDED");
        insertAccount("b", "BUYER", "DEACTIVATED");
        insertAccount("c", "STAFF", "DISABLED");
        jdbc.update("UPDATE mercato_iam.accounts SET anonymized_at = now() WHERE account_id = 'b'");

        assertThat(jdbc.update("UPDATE mercato_iam.accounts SET email = 'same@example.com'")).isEqualTo(5);
    }

    // roles

    @Test
    void rejectsDuplicateRoleCode() {
        assertRejectedBy("uq_roles_code", () -> insertRole("OPS_ADMIN", "STAFF", "PLATFORM", false));
    }

    @Test
    void rejectsOtherRoleClaimingReservedPermissions() {
        assertRejectedBy("chk_roles_allows_reserved", () -> insertRole("SHIPPER", "STAFF", "PLATFORM", true));
    }

    @Test
    void rejectsSuperAdminWithoutReservedFlag() {
        jdbc.update("DELETE FROM mercato_iam.role_permissions WHERE role_id = ?", roleId("SUPER_ADMIN"));

        assertRejectedBy("chk_roles_allows_reserved", () -> jdbc.update(
                "UPDATE mercato_iam.roles SET allows_reserved = FALSE WHERE role_code = 'SUPER_ADMIN'"));
    }

    @Test
    void rejectsRoleWithUnknownRealm() {
        assertRejectedBy("chk_roles_realm_type", () -> insertRole("SHIPPER", "PARTNER", "PLATFORM", false));
    }

    @Test
    void rejectsRoleWithUnknownScopeType() {
        assertRejectedBy("fk_roles_scope_type", () -> insertRole("SHIPPER", "STAFF", "WAREHOUSE", false));
    }

    @Test
    void rejectsRoleVersionBelowOne() {
        assertRejectedBy("chk_roles_version", () -> jdbc.update("UPDATE mercato_iam.roles SET version = 0"));
    }

    // role_permissions

    @Test
    void rejectsReservedPermissionInOtherRole() {
        assertRejectedBy("chk_role_permissions_reserved", () -> grant("OPS_ADMIN", "iam:role:manage", false, true));
    }

    @Test
    void rejectsReservedPermissionWithForgedRoleFlag() {
        assertRejectedBy("fk_role_permissions_role", () -> grant("OPS_ADMIN", "iam:role:manage", true, true));
    }

    @Test
    void rejectsReservedPermissionWithForgedPermissionFlag() {
        assertRejectedBy("fk_role_permissions_permission", () -> grant("OPS_ADMIN", "iam:role:manage", false, false));
    }

    @Test
    void rejectsReservingPermissionHeldByOtherRole() {
        assertRejectedBy("fk_role_permissions_permission", () -> jdbc.update(
                "UPDATE mercato_iam.permissions SET is_reserved = TRUE WHERE permission_code = 'order:ship'"));
    }

    // account_roles

    @Test
    void rejectsStaffRoleForBuyerWhenRealmMatchesRole() {
        assertRejectedBy("fk_account_roles_account",
                () -> assign(BUYER_ID, "STAFF", roleId("OPS_ADMIN"), "PLATFORM", null));
    }

    @Test
    void rejectsStaffRoleForBuyerWhenRealmMatchesAccount() {
        assertRejectedBy("fk_account_roles_role",
                () -> assign(BUYER_ID, "BUYER", roleId("OPS_ADMIN"), "PLATFORM", null));
    }

    @Test
    void rejectsBuyerRoleForStaffWhenRealmMatchesRole() {
        assertRejectedBy("fk_account_roles_account",
                () -> assign(STAFF_ID, "BUYER", roleId("BUYER"), "PLATFORM", null));
    }

    @Test
    void rejectsBuyerRoleForStaffWhenRealmMatchesAccount() {
        assertRejectedBy("fk_account_roles_role",
                () -> assign(STAFF_ID, "STAFF", roleId("BUYER"), "PLATFORM", null));
    }

    @Test
    void rejectsChangingRealmOfAssignedAccount() {
        assign(BUYER_ID, "BUYER", roleId("BUYER"), "PLATFORM", null);

        assertRejectedBy("fk_account_roles_account", () -> jdbc.update(
                "UPDATE mercato_iam.accounts SET realm_type = 'STAFF' WHERE account_id = ?", BUYER_ID));
    }

    @Test
    void rejectsScopeTypeDifferentFromRole() {
        assertRejectedBy("fk_account_roles_role",
                () -> assign(STAFF_ID, "STAFF", roleId("OPS_ADMIN"), "SELLER", "sel_self_operated"));
    }

    @Test
    void rejectsPlatformAssignmentWithScopeId() {
        assertRejectedBy("chk_account_roles_scope",
                () -> assign(STAFF_ID, "STAFF", roleId("OPS_ADMIN"), "PLATFORM", "sel_self_operated"));
    }

    @Test
    void rejectsSellerAssignmentWithoutScopeId() {
        UUID sellerRole = insertRole("SELLER_OWNER", "BUYER", "SELLER", false);

        assertRejectedBy("chk_account_roles_scope", () -> assign(BUYER_ID, "BUYER", sellerRole, "SELLER", null));
    }

    @Test
    void rejectsUnknownSeller() {
        UUID sellerRole = insertRole("SELLER_OWNER", "BUYER", "SELLER", false);

        assertRejectedBy("fk_account_roles_seller",
                () -> assign(BUYER_ID, "BUYER", sellerRole, "SELLER", "sel_missing"));
    }

    @Test
    void rejectsWritingSellerIdDirectly() {
        PSQLException error = rejection(() -> jdbc.update("""
                INSERT INTO mercato_iam.account_roles
                    (assignment_id, account_id, realm_type, role_id, scope_type, seller_id, granted_by, created_at)
                VALUES (?, ?, 'STAFF', ?, 'PLATFORM', 'sel_self_operated', 'SYSTEM', now())
                """, UUID.randomUUID(), STAFF_ID, roleId("OPS_ADMIN")));

        assertThat(error.getSQLState()).as("generated_always").isEqualTo("428C9");
    }

    @Test
    void rejectsDuplicatePlatformAssignmentWithNullScope() {
        assign(STAFF_ID, "STAFF", roleId("OPS_ADMIN"), "PLATFORM", null);

        assertRejectedBy("uq_account_roles_assignment",
                () -> assign(STAFF_ID, "STAFF", roleId("OPS_ADMIN"), "PLATFORM", null));
    }

    @Test
    void rejectsDuplicateSellerAssignment() {
        UUID sellerRole = insertRole("SELLER_OWNER", "BUYER", "SELLER", false);
        assign(BUYER_ID, "BUYER", sellerRole, "SELLER", "sel_self_operated");

        assertRejectedBy("uq_account_roles_assignment",
                () -> assign(BUYER_ID, "BUYER", sellerRole, "SELLER", "sel_self_operated"));
    }

    @Test
    void derivesSellerIdOnlyForSellerScope() {
        assign(BUYER_ID, "BUYER", insertRole("SELLER_OWNER", "BUYER", "SELLER", false), "SELLER", "sel_self_operated");
        jdbc.update("INSERT INTO mercato_iam.scope_types VALUES ('WAREHOUSE', 'One warehouse')");
        assign(STAFF_ID, "STAFF", insertRole("WAREHOUSE_STAFF", "STAFF", "WAREHOUSE", false), "WAREHOUSE", "wh-1");

        assertThat(jdbc.queryForList(
                "SELECT scope_id || ':' || COALESCE(seller_id, '-') FROM mercato_iam.account_roles ORDER BY scope_id",
                String.class)).containsExactly("sel_self_operated:sel_self_operated", "wh-1:-");
    }

    // keycloak_sync_tasks

    @Test
    void acceptsConsistentSyncTask() {
        assertThat(insertSyncTask(1, 0, "now()", 0, "'worker'", "now()")).isEqualTo(1);
    }

    @Test
    void rejectsSyncTaskForUnknownAccount() {
        insertSyncTask(1, 1, "NULL", 0, "NULL", "NULL");

        assertRejectedBy("fk_keycloak_sync_tasks_account",
                () -> jdbc.update("UPDATE mercato_iam.keycloak_sync_tasks SET account_id = 'missing'"));
    }

    @Test
    void rejectsPendingSyncTaskWithoutPendingSince() {
        assertRejectedBy("chk_keycloak_sync_tasks_pending", () -> insertSyncTask(2, 1, "NULL", 0, "NULL", "NULL"));
    }

    @Test
    void rejectsSyncedTaskWithPendingSince() {
        assertRejectedBy("chk_keycloak_sync_tasks_pending", () -> insertSyncTask(1, 1, "now()", 0, "NULL", "NULL"));
    }

    @Test
    void rejectsNegativeSyncedVersion() {
        assertRejectedBy("chk_keycloak_sync_tasks_version", () -> insertSyncTask(0, -1, "now()", 0, "NULL", "NULL"));
    }

    @Test
    void rejectsSyncedVersionAheadOfRequested() {
        assertRejectedBy("chk_keycloak_sync_tasks_version", () -> insertSyncTask(1, 2, "NULL", 0, "NULL", "NULL"));
    }

    @Test
    void rejectsNegativeAttemptCount() {
        assertRejectedBy("chk_keycloak_sync_tasks_attempt", () -> insertSyncTask(1, 1, "NULL", -1, "NULL", "NULL"));
    }

    @Test
    void rejectsSyncTaskLeaseWithoutExpiry() {
        assertRejectedBy("chk_keycloak_sync_tasks_lease", () -> insertSyncTask(1, 1, "NULL", 0, "'worker'", "NULL"));
    }

    @Test
    void rejectsSyncTaskLeaseWithoutOwner() {
        assertRejectedBy("chk_keycloak_sync_tasks_lease", () -> insertSyncTask(1, 1, "NULL", 0, "NULL", "now()"));
    }

    // keycloak_event_cursors

    @Test
    void rejectsCursorWithUnknownRealm() {
        assertRejectedBy("chk_keycloak_event_cursors_realm", () -> jdbc.update(
                "INSERT INTO mercato_iam.keycloak_event_cursors (realm_type, stream) VALUES ('PARTNER', 'USER')"));
    }

    @Test
    void rejectsCursorWithUnknownStream() {
        assertRejectedBy("chk_keycloak_event_cursors_stream", () -> jdbc.update(
                "INSERT INTO mercato_iam.keycloak_event_cursors (realm_type, stream) VALUES ('BUYER', 'SYSTEM')"));
    }

    @Test
    void rejectsCursorLeaseWithoutExpiry() {
        assertRejectedBy("chk_keycloak_event_cursors_lease", () -> jdbc.update(
                "UPDATE mercato_iam.keycloak_event_cursors SET lease_owner = 'worker'"));
    }

    @Test
    void rejectsCursorLeaseWithoutOwner() {
        assertRejectedBy("chk_keycloak_event_cursors_lease", () -> jdbc.update(
                "UPDATE mercato_iam.keycloak_event_cursors SET lease_until = now()"));
    }

    // audit_logs

    @Test
    void acceptsFailedKeycloakEvent() {
        insertAudit("FAILED", "KEYCLOAK", "kc_1", T0);

        assertThat(count("mercato_iam.audit_logs WHERE outcome = 'FAILED'")).isEqualTo(1);
    }

    @Test
    void rejectsUnknownAuditOutcome() {
        assertRejectedBy("chk_audit_logs_outcome", () -> insertAudit("UNKNOWN", "MERCATO", null, "NULL"));
    }

    @Test
    void rejectsUnknownAuditSource() {
        assertRejectedBy("chk_audit_logs_source", () -> insertAudit("SUCCESS", "OTHER", null, "NULL"));
    }

    @Test
    void rejectsKeycloakAuditWithoutEventKey() {
        assertRejectedBy("chk_audit_logs_source_event", () -> insertAudit("SUCCESS", "KEYCLOAK", null, T0));
    }

    @Test
    void rejectsKeycloakAuditWithoutOccurredAt() {
        assertRejectedBy("chk_audit_logs_source_event", () -> insertAudit("SUCCESS", "KEYCLOAK", "kc_1", "NULL"));
    }

    @Test
    void rejectsMercatoAuditWithEventKey() {
        assertRejectedBy("chk_audit_logs_source_event", () -> insertAudit("SUCCESS", "MERCATO", "kc_1", "NULL"));
    }

    @Test
    void rejectsMercatoAuditWithOccurredAt() {
        assertRejectedBy("chk_audit_logs_source_event", () -> insertAudit("SUCCESS", "MERCATO", null, T0));
    }

    @Test
    void rejectsDuplicateKeycloakEvent() {
        insertAudit("SUCCESS", "KEYCLOAK", "kc_1", T0);

        assertRejectedBy("uq_audit_logs_source_event", () -> insertAudit("SUCCESS", "KEYCLOAK", "kc_1", T0));
    }

    // audit_client_info

    @Test
    void rejectsClientInfoWithoutAudit() {
        assertRejectedBy("fk_audit_client_info_audit", () -> insertClientInfo(UUID.randomUUID(), "now()"));
    }

    @Test
    void rejectsUpdatingClientInfo() {
        insertClientInfo(insertAudit("SUCCESS", "MERCATO", null, "NULL"), "now() - interval '1 day'");

        assertThatThrownBy(() -> jdbc.update("UPDATE mercato_iam.audit_client_info SET ip_address = NULL"))
                .hasMessageContaining("audit_client_info does not permit UPDATE");
    }

    @Test
    void rejectsTruncatingClientInfo() {
        assertThatThrownBy(() -> jdbc.execute("TRUNCATE mercato_iam.audit_client_info"))
                .hasMessageContaining("audit_client_info does not permit TRUNCATE");
    }

    @Test
    void rejectsDeletingClientInfoBeforePurgeAfter() {
        insertClientInfo(insertAudit("SUCCESS", "MERCATO", null, "NULL"), "now() + interval '1 day'");

        assertThatThrownBy(() -> jdbc.update("DELETE FROM mercato_iam.audit_client_info"))
                .hasMessageContaining("cannot be deleted before purge_after");
    }

    @Test
    void deletesExpiredClientInfoAndKeepsAudit() {
        UUID auditId = insertAudit("SUCCESS", "MERCATO", null, "NULL");
        insertClientInfo(auditId, "now() - interval '1 day'");

        assertThat(jdbc.update("DELETE FROM mercato_iam.audit_client_info WHERE purge_after <= now()")).isEqualTo(1);
        assertThat(count("mercato_iam.audit_logs WHERE audit_id = '" + auditId + "'")).isEqualTo(1);
    }

    // Structure and seeds

    @Test
    void foreignKeysNeverCascade() {
        List<String> actions = jdbc.queryForList("""
                SELECT DISTINCT confdeltype::text || confupdtype::text FROM pg_constraint
                WHERE contype = 'f' AND connamespace = 'mercato_iam'::regnamespace
                """, String.class);

        assertThat(actions).as("a = NO ACTION for delete and update").containsExactly("aa");
    }

    @Test
    void createsDesignedIndexes() {
        List<String> indexes = jdbc.queryForList("""
                SELECT indexname || ' ' || substring(indexdef FROM 'USING btree (.*)$') FROM pg_indexes
                WHERE schemaname = 'mercato_iam'
                """, String.class);

        assertThat(indexes).contains(
                "idx_accounts_list (realm_type, status, created_at DESC, account_id DESC)",
                "idx_accounts_realm_created (realm_type, created_at DESC, account_id DESC)",
                "idx_accounts_email_lower (lower((email)::text))",
                "idx_account_roles_role_account (role_id, account_id)",
                "uq_account_roles_assignment (account_id, role_id, scope_id) NULLS NOT DISTINCT",
                "idx_keycloak_sync_tasks_pending (next_attempt_at) WHERE (requested_version > synced_version)",
                "idx_audit_logs_event_time (COALESCE(occurred_at, created_at) DESC, audit_id DESC)",
                "uq_audit_logs_source_event (source, source_event_key) WHERE (source_event_key IS NOT NULL)",
                "idx_audit_client_info_purge_after (purge_after)");
    }

    @Test
    void seedsScopeTypesRolesAndCursors() {
        assertThat(jdbc.queryForList("SELECT scope_type FROM mercato_iam.scope_types", String.class))
                .containsExactlyInAnyOrder("PLATFORM", "SELLER");
        assertThat(jdbc.queryForList("""
                SELECT concat_ws(' ', role_code, realm_type, scope_type, is_system, allows_reserved, version)
                FROM mercato_iam.roles
                """, String.class)).containsExactlyInAnyOrder(
                "SUPER_ADMIN STAFF PLATFORM t t 1",
                "OPS_ADMIN STAFF PLATFORM f f 1",
                "BUYER BUYER PLATFORM t f 1");
        assertThat(jdbc.queryForList("""
                SELECT realm_type || ' ' || stream FROM mercato_iam.keycloak_event_cursors
                WHERE pulled_until IS NULL AND last_success_at IS NULL
                """, String.class)).containsExactlyInAnyOrder("BUYER USER", "BUYER ADMIN", "STAFF USER", "STAFF ADMIN");
    }

    @Test
    void seedsPermissionsWithExactlySixReserved() {
        assertThat(count("mercato_iam.permissions")).isEqualTo(34);
        assertThat(jdbc.queryForList(
                "SELECT permission_code FROM mercato_iam.permissions WHERE is_reserved", String.class))
                .containsExactlyInAnyOrder("iam:role:manage", "iam:account:create", "iam:account:disable",
                        "iam:account:suspend", "iam:account:unlock", "payment:refund:manual_settle");
    }

    @Test
    void seedsRolePermissionMatrix() {
        assertThat(permissionsOf("SUPER_ADMIN")).containsExactlyInAnyOrder(
                "iam:account:read", "iam:account:create", "iam:account:disable", "iam:account:suspend",
                "iam:account:unlock", "iam:role:read", "iam:role:manage", "audit:log:read", "outbox:event:read",
                "payment:refund:manual_settle", "outbox:event:replay", "catalog:product:read", "catalog:product:write", "catalog:product:publish",
                "catalog:category:write", "inventory:stock:read", "inventory:stock:adjust",
                "order:read", "order:ship", "order:cancel",
                "payment:refund:read", "payment:refund:retry", "payment:reconciliation:read",
                "payment:reconciliation:run", "payment:reconciliation:resolve",
                "iam:self:read", "iam:self:revoke_sessions");
        assertThat(permissionsOf("OPS_ADMIN")).containsExactlyInAnyOrder(
                "outbox:event:read", "catalog:product:read", "catalog:product:write", "catalog:product:publish",
                "catalog:category:write", "inventory:stock:read", "inventory:stock:adjust",
                "order:read", "order:ship", "order:cancel",
                "payment:refund:read", "payment:refund:retry", "payment:reconciliation:read",
                "payment:reconciliation:run", "payment:reconciliation:resolve",
                "iam:self:read", "iam:self:revoke_sessions");
        assertThat(permissionsOf("BUYER")).containsExactlyInAnyOrder(
                "iam:self:read", "iam:self:revoke_sessions", "cart:own:manage", "checkout:own:create",
                "order:own:read", "order:own:cancel", "order:own:confirm_receipt",
                "payment:own:create", "payment:own:read");
    }

    @Test
    void repeatingPaymentMigrationPreservesPermissionsAndGrants() {
        ScriptUtils.executeSqlScript(connection,
                new ClassPathResource("db/migration/iam/V6__add_payment_permissions.sql"));

        seedsPermissionsWithExactlySixReserved();
        seedsRolePermissionMatrix();
    }

    @Test
    void repeatingStockReadMigrationKeepsOnlyTheTwoStaffGrants() {
        ScriptUtils.executeSqlScript(connection,
                new ClassPathResource("db/migration/iam/V4__add_inventory_stock_read_permission.sql"));

        assertThat(count("mercato_iam.permissions WHERE permission_code = 'inventory:stock:read' AND NOT is_reserved"))
                .isEqualTo(1);
        assertThat(jdbc.queryForList("""
                SELECT r.role_code FROM mercato_iam.role_permissions rp
                JOIN mercato_iam.roles r ON r.role_id = rp.role_id
                WHERE rp.permission_code = 'inventory:stock:read'
                """, String.class)).containsExactlyInAnyOrder("SUPER_ADMIN", "OPS_ADMIN");
    }

    @Test
    void repeatingConfirmReceiptMigrationKeepsOnlyTheBuyerGrant() {
        ScriptUtils.executeSqlScript(connection,
                new ClassPathResource("db/migration/iam/V5__add_order_confirm_receipt_permission.sql"));

        assertThat(count("mercato_iam.permissions WHERE permission_code = 'order:own:confirm_receipt' AND NOT is_reserved"))
                .isEqualTo(1);
        assertThat(jdbc.queryForList("""
                SELECT r.role_code FROM mercato_iam.role_permissions rp
                JOIN mercato_iam.roles r ON r.role_id = rp.role_id
                WHERE rp.permission_code = 'order:own:confirm_receipt'
                """, String.class)).containsExactly("BUYER");
    }

    // Upgrade from V2

    @Test
    void abortsAndRollsBackWhenUsersProfileHasRows() {
        String url = createDatabase("profile_not_empty");
        flyway(url, "2").migrate();
        JdbcTemplate database = jdbcTemplate(url);
        database.update("""
                INSERT INTO mercato_iam.users_profile (subject_id, realm, status, created_at, updated_at)
                VALUES ('legacy', 'mercato-buyer', 'ACTIVE', now(), now())
                """);

        assertThatThrownBy(() -> flyway(url, "latest").migrate())
                .isInstanceOf(FlywayException.class)
                .hasMessageContaining("users_profile is not empty");

        assertThat(database.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'mercato_iam'", String.class))
                .containsExactlyInAnyOrder("flyway_schema_history", "users_profile", "sellers", "audit_logs");
        assertThat(database.queryForObject("SELECT count(*) FROM mercato_iam.users_profile", Integer.class))
                .isEqualTo(1);
        assertThat(database.queryForObject("""
                SELECT count(*) FROM information_schema.columns
                WHERE table_schema = 'mercato_iam' AND table_name = 'audit_logs' AND column_name = 'source'
                """, Integer.class)).isZero();

        // Once the rows are resolved, the same migration runs without a Flyway repair.
        database.update("DELETE FROM mercato_iam.users_profile");
        assertThat(flyway(url, "latest").migrate().migrationsExecuted).isEqualTo(4);
    }

    @Test
    void keepsExistingAuditRowsAndUsersProfileTable() {
        String url = createDatabase("existing_audit");
        flyway(url, "2").migrate();
        JdbcTemplate database = jdbcTemplate(url);
        database.update("""
                INSERT INTO mercato_iam.audit_logs (audit_id, actor_id, actor_role, actor_realm, action,
                    resource_type, resource_id, outcome, correlation_id, created_at)
                VALUES (?, 'a', 'ADMIN', 'mercato-staff', 'X', 'T', '1', 'DENIED', 'c', now())
                """, UUID.randomUUID());

        flyway(url, "latest").migrate();

        assertThat(database.queryForObject("""
                SELECT count(*) FROM mercato_iam.audit_logs
                WHERE actor_role = 'ADMIN' AND source = 'MERCATO' AND source_event_key IS NULL AND occurred_at IS NULL
                """, Integer.class)).isEqualTo(1);
        assertThat(database.queryForObject("SELECT count(*) FROM mercato_iam.users_profile", Integer.class)).isZero();
    }

    private static void assertRejectedBy(String constraint, Runnable statement) {
        assertThat(rejection(statement).getServerErrorMessage().getConstraint()).isEqualTo(constraint);
    }

    private static PSQLException rejection(Runnable statement) {
        DataAccessException error = catchThrowableOfType(DataAccessException.class, statement::run);
        assertThat(error).as("the database must reject the statement").isNotNull();
        return (PSQLException) error.getMostSpecificCause();
    }

    private void insertAccount(String id, String realmType, String status) {
        jdbc.update("""
                INSERT INTO mercato_iam.accounts (account_id, realm_type, status, version, created_at, updated_at)
                VALUES (?, ?, ?, 1, now(), now())
                """, id, realmType, status);
    }

    private UUID insertRole(String code, String realmType, String scopeType, boolean allowsReserved) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO mercato_iam.roles (role_id, role_code, realm_type, scope_type, display_name,
                    is_system, allows_reserved, version, created_at, updated_at)
                VALUES (?, ?, ?, ?, 'Test', FALSE, ?, 1, now(), now())
                """, id, code, realmType, scopeType, allowsReserved);
        return id;
    }

    private UUID roleId(String code) {
        return jdbc.queryForObject("SELECT role_id FROM mercato_iam.roles WHERE role_code = ?", UUID.class, code);
    }

    private List<String> permissionsOf(String roleCode) {
        return jdbc.queryForList(
                "SELECT permission_code FROM mercato_iam.role_permissions WHERE role_id = ?",
                String.class, roleId(roleCode));
    }

    private void grant(String roleCode, String permission, boolean allowsReserved, boolean reserved) {
        jdbc.update("INSERT INTO mercato_iam.role_permissions VALUES (?, ?, ?, ?, now())",
                roleId(roleCode), permission, allowsReserved, reserved);
    }

    private void assign(String accountId, String realmType, UUID roleId, String scopeType, String scopeId) {
        jdbc.update("""
                INSERT INTO mercato_iam.account_roles
                    (assignment_id, account_id, realm_type, role_id, scope_type, scope_id, granted_by, created_at)
                VALUES (?, ?, ?, ?, ?, ?, 'SYSTEM', now())
                """, UUID.randomUUID(), accountId, realmType, roleId, scopeType, scopeId);
    }

    /** Time and lease arguments are SQL expressions. */
    private int insertSyncTask(
            long requested, long synced, String pendingSince, int attempts, String leaseOwner, String leaseUntil) {
        return jdbc.update("""
                INSERT INTO mercato_iam.keycloak_sync_tasks (account_id, requested_version, synced_version,
                    logout_requested, unlock_requested, setup_email_requested, attempt_count, next_attempt_at,
                    pending_since, lease_owner, lease_until, updated_at)
                VALUES (?, ?, ?, TRUE, FALSE, FALSE, ?, now(), %s, %s, %s, now())
                """.formatted(pendingSince, leaseOwner, leaseUntil), BUYER_ID, requested, synced, attempts);
    }

    /** {@code occurredAt} is an SQL expression. */
    private UUID insertAudit(String outcome, String source, String eventKey, String occurredAt) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO mercato_iam.audit_logs (audit_id, actor_id, actor_role, actor_realm, action,
                    resource_type, resource_id, outcome, correlation_id, created_at,
                    source, source_event_key, occurred_at)
                VALUES (?, 'SYSTEM', 'SYSTEM', 'SYSTEM', 'X', 'T', '1', ?, 'c', now(), ?, ?, %s)
                """.formatted(occurredAt), id, outcome, source, eventKey);
        return id;
    }

    private void insertClientInfo(UUID auditId, String purgeAfter) {
        jdbc.update("INSERT INTO mercato_iam.audit_client_info VALUES (?, '192.0.2.1', NULL, " + purgeAfter + ")",
                auditId);
    }

    private int count(String fromClause) {
        return jdbc.queryForObject("SELECT count(*) FROM " + fromClause, Integer.class);
    }

    private static String createDatabase(String name) {
        jdbcTemplate(POSTGRES.getJdbcUrl()).execute("CREATE DATABASE " + name);
        return POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/" + name);
    }

    private static JdbcTemplate jdbcTemplate(String url) {
        return new JdbcTemplate(new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword()));
    }

    private static Flyway flyway(String url, String target) {
        return Flyway.configure()
                .dataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword())
                .schemas("mercato_iam")
                .locations("classpath:db/migration/iam")
                .target(target)
                .load();
    }
}

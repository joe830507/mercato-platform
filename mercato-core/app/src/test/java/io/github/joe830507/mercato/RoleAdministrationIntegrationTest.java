package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Roles, their permissions and their assignment to staff under {@code /api/v1/admin/iam}. */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + TestTokens.BUYER_ISSUER,
                "mercato.security.staff.issuer-uri=" + TestTokens.STAFF_ISSUER,
                "mercato.security.authorization-source=database",
                "mercato.iam.admin-api.enabled=true"
        }
)
@Import(TestTokens.Decoders.class)
class RoleAdministrationIntegrationTest {

    private static final String IAM = "/api/v1/admin/iam";
    private static final String REASON = "依工單申請處理";
    private static final String SUPER_ADMIN = "019403f0-8a1c-7b2e-9c44-000000000001";
    private static final String OPS_ADMIN = "019403f0-8a1c-7b2e-9c44-000000000002";
    private static final String BUYER = "019403f0-8a1c-7b2e-9c44-000000000003";
    private static final String LOCK_SUPER_ADMIN =
            "SELECT 1 FROM mercato_iam.roles WHERE role_code = 'SUPER_ADMIN' FOR UPDATE";
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MeterRegistry meters;

    private AccountRows rows;
    private String admin;

    /** Leaves one SUPER_ADMIN and the three roles of the migration. */
    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM mercato_iam.account_roles");
        jdbc.update("DELETE FROM mercato_iam.accounts");
        jdbc.update("""
                DELETE FROM mercato_iam.role_permissions WHERE role_id NOT IN (?::uuid, ?::uuid, ?::uuid)
                """, SUPER_ADMIN, OPS_ADMIN, BUYER);
        jdbc.update("DELETE FROM mercato_iam.roles WHERE role_id NOT IN (?::uuid, ?::uuid, ?::uuid)",
                SUPER_ADMIN, OPS_ADMIN, BUYER);
        rows = new AccountRows(jdbc);
        admin = account("STAFF", "ACTIVE", "SUPER_ADMIN");
    }

    // ---- Assigning ----

    @Test
    void assigningARoleGrantsItAtOnceAndIsAudited() throws Exception {
        String staff = account("STAFF", "ACTIVE");
        double before = changed("ROLE_ASSIGN");
        assertProblem(get(staff, "/api/v1/admin/me"), 403, "FORBIDDEN");

        HttpResponse<String> response = assign(admin, staff, OPS_ADMIN);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        JsonNode body = json(response);
        assertThat(body.propertyNames()).containsExactlyInAnyOrder(
                "assignmentId", "roleId", "roleCode", "scopeType", "scopeId", "createdAt");
        assertThat(body.get("roleId").asString()).isEqualTo(OPS_ADMIN);
        assertThat(body.get("roleCode").asString()).isEqualTo("OPS_ADMIN");
        assertThat(body.get("scopeType").asString()).isEqualTo("PLATFORM");
        assertThat(body.get("scopeId").isNull()).isTrue();
        String assignmentId = body.get("assignmentId").asString();
        assertThat(get(staff, "/api/v1/admin/me").statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForMap("""
                SELECT granted_by, realm_type, scope_id, seller_id FROM mercato_iam.account_roles
                WHERE assignment_id = ?::uuid
                """, assignmentId)).containsEntry("granted_by", admin).containsEntry("realm_type", "STAFF")
                .containsEntry("scope_id", null).containsEntry("seller_id", null);

        assertThat(jdbc.queryForMap("""
                SELECT actor_id, actor_role, outcome, reason, before_state::text AS before, after_state::text AS after,
                       metadata ->> 'assignmentId' AS assignment, metadata ->> 'actorRoles' AS roles
                FROM mercato_iam.audit_logs
                WHERE action = 'ROLE_ASSIGN' AND resource_type = 'account' AND resource_id = ?
                """, staff)).containsAllEntriesOf(Map.of(
                "actor_id", admin, "actor_role", "SUPER_ADMIN", "outcome", "SUCCESS", "reason", REASON,
                "after", "{\"scopeId\": null, \"roleCode\": \"OPS_ADMIN\", \"scopeType\": \"PLATFORM\"}",
                "assignment", assignmentId, "roles", "[\"SUPER_ADMIN\"]")).containsEntry("before", null);
        assertThat(changed("ROLE_ASSIGN")).isEqualTo(before + 1);

        HttpResponse<String> repeated = assign(admin, staff, OPS_ADMIN);
        assertThat(repeated.statusCode()).as("already assigned").isEqualTo(200);
        assertThat(json(repeated)).isEqualTo(body);
        assertThat(audit("ROLE_ASSIGN", staff)).containsExactly("SUCCESS:");
        assertThat(changed("ROLE_ASSIGN")).isEqualTo(before + 1);
    }

    @Test
    void simultaneousAssignmentsCreateOne() throws Exception {
        String staff = account("STAFF", "ACTIVE");
        List<CompletableFuture<HttpResponse<String>>> requests =
                Stream.generate(() -> sendAsync(assignRequest(admin, staff, OPS_ADMIN))).limit(8).toList();

        assertThat(requests.stream().map(request -> request.join().statusCode()).sorted())
                .containsExactly(200, 200, 200, 200, 200, 200, 200, 201);
        assertThat(rows.roles(staff)).isEqualTo(1);
        assertThat(audit("ROLE_ASSIGN", staff)).containsExactly("SUCCESS:");
    }

    @Test
    void rolesOfADisabledAccountCanBeChanged() throws Exception {
        String staff = account("STAFF", "DISABLED");
        String assignmentId = json(assign(admin, staff, OPS_ADMIN)).get("assignmentId").asString();
        assertProblem(get(staff, "/api/v1/admin/me"), 403, "ACCOUNT_NOT_ACTIVE");
        ok(revoke(admin, staff, assignmentId));
        assertThat(rows.roles(staff)).isZero();
    }

    @Test
    void assignmentsThatDoNotApplyAreRefusedAndAudited() throws Exception {
        String buyer = account("BUYER", "ACTIVE", "BUYER");
        String unknown = UUID.randomUUID().toString();

        assertProblem(assign(admin, buyer, OPS_ADMIN), 409, "INVALID_STATUS_TRANSITION");
        assertProblem(assign(admin, unknown, OPS_ADMIN), 404, "NOT_FOUND");
        assertProblem(assign(admin, admin, OPS_ADMIN), 403, "SELF_ROLE_CHANGE_FORBIDDEN");
        assertProblem(assign(admin, admin, SUPER_ADMIN), 403, "SELF_ROLE_CHANGE_FORBIDDEN");

        assertThat(rows.roles(buyer)).isEqualTo(1);
        assertThat(rows.roles(admin)).isEqualTo(1);
        assertThat(audit("ROLE_ASSIGN", buyer)).containsExactly("DENIED:INVALID_STATUS_TRANSITION");
        assertThat(audit("ROLE_ASSIGN", unknown)).containsExactly("DENIED:NOT_FOUND");
        assertThat(audit("ROLE_ASSIGN", admin)).containsExactly(
                "DENIED:SELF_ROLE_CHANGE_FORBIDDEN", "DENIED:SELF_ROLE_CHANGE_FORBIDDEN");
        assertThat(jdbc.queryForObject("SELECT metadata ->> 'roleCode' FROM mercato_iam.audit_logs WHERE resource_id = ?",
                String.class, buyer)).as("what was attempted").isEqualTo("OPS_ADMIN");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "roleId    | REQUIRED      | -                                    | PLATFORM | -",
            "roleId    | INVALID_VALUE | 019403f0-8a1c-7b2e-9c44-0000000000ff | PLATFORM | -",
            "roleId    | INVALID_VALUE | " + BUYER + "                        | PLATFORM | -",
            "scopeType | REQUIRED      | " + OPS_ADMIN + "                    | -        | -",
            "scopeType | INVALID_VALUE | " + OPS_ADMIN + "                    | SELLER   | sel_self_operated",
            "scopeId   | INVALID_VALUE | " + OPS_ADMIN + "                    | PLATFORM | sel_self_operated"
    })
    void invalidAssignmentsAre400EvenForOneself(
            String field, String code, String roleId, String scopeType, String scopeId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roleId", roleId);
        body.put("scopeType", scopeType);
        body.put("scopeId", scopeId);
        body.put("reason", REASON);
        assertInvalidField(send("POST", admin, "/accounts/" + admin + "/roles", body), field, code);
        assertThat(audit("ROLE_ASSIGN", admin)).isEmpty();
    }

    /** The role being assigned is locked as well, unlike for changes of the account status. */
    @ParameterizedTest
    @CsvSource({
            "roles,         role_code,  SUPER_ADMIN",
            "roles,         role_code,  OPS_ADMIN",
            "accounts,      account_id, ''"
    })
    void anAssignmentThatCannotGetItsLockEndsIn503AndChangesNothing(String table, String column, String key)
            throws Exception {
        String staff = account("STAFF", "ACTIVE");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT 1 FROM mercato_iam." + table + " WHERE " + column + " = '"
                    + (key.isEmpty() ? staff : key) + "' FOR UPDATE");
            long start = System.nanoTime();
            HttpResponse<String> response = assign(admin, staff, OPS_ADMIN);
            Duration waited = Duration.ofNanos(System.nanoTime() - start);
            connection.rollback();

            assertProblem(response, 503, "SERVICE_UNAVAILABLE");
            assertThat(waited).isBetween(Duration.ofMillis(2900), Duration.ofSeconds(6));
        }
        assertThat(rows.roles(staff)).isZero();
        assertThat(audit("ROLE_ASSIGN", staff)).as("neither SUCCESS nor DENIED").isEmpty();

        assertThat(assign(admin, staff, OPS_ADMIN).statusCode()).isEqualTo(201);
    }

    @Test
    void theOtherRoleChangesAlsoEndIn503WithoutTheLock() throws Exception {
        String staff = account("STAFF", "ACTIVE", "OPS_ADMIN");
        String clerk = role("SHIPPING_CLERK", "order:read");
        String assignmentId = assignmentOf(staff);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute(LOCK_SUPER_ADMIN);
            var requests = Stream.of(
                    revokeRequest(admin, staff, assignmentId),
                    createRequest("OTHER_CLERK", "order:read"),
                    replaceRequest(admin, clerk, 1, "order:ship")).map(this::sendAsync).toList();
            for (var request : requests) {
                assertProblem(request.join(), 503, "SERVICE_UNAVAILABLE");
            }
            connection.rollback();
        }
        assertThat(rows.roles(staff)).isEqualTo(1);
        assertThat(permissionsOf("OTHER_CLERK")).isEmpty();
        assertThat(permissionsOf("SHIPPING_CLERK")).containsExactly("order:read");
        assertThat(audit("ROLE_REVOKE", staff)).isEmpty();
        assertThat(audit("ROLE_PERMISSIONS_REPLACE", clerk)).isEmpty();
    }

    // ---- Withdrawing ----

    @Test
    void withdrawingARoleEndsAccessAtOnceAndIsAudited() throws Exception {
        String staff = account("STAFF", "ACTIVE", "OPS_ADMIN");
        String assignmentId = assignmentOf(staff);
        assertThat(get(staff, "/api/v1/admin/me").statusCode()).isEqualTo(200);

        JsonNode body = ok(revoke(admin, staff, assignmentId));

        assertThat(body.propertyNames()).containsExactlyInAnyOrder("assignmentId", "accountId");
        assertThat(body.get("assignmentId").asString()).isEqualTo(assignmentId);
        assertThat(body.get("accountId").asString()).isEqualTo(staff);
        assertProblem(get(staff, "/api/v1/admin/me"), 403, "FORBIDDEN");
        assertThat(jdbc.queryForMap("""
                SELECT outcome, before_state::text AS before, after_state::text AS after,
                       metadata ->> 'assignmentId' AS assignment
                FROM mercato_iam.audit_logs WHERE action = 'ROLE_REVOKE' AND resource_id = ?
                """, staff)).containsEntry("outcome", "SUCCESS").containsEntry("after", null)
                .containsEntry("before", "{\"scopeId\": null, \"roleCode\": \"OPS_ADMIN\", \"scopeType\": \"PLATFORM\"}")
                .containsEntry("assignment", assignmentId);

        assertProblem(revoke(admin, staff, assignmentId), 404, "NOT_FOUND");
        assertThat(audit("ROLE_REVOKE", staff)).containsExactly("SUCCESS:", "DENIED:NOT_FOUND");
    }

    @Test
    void withdrawalsThatDoNotApplyAreRefusedAndAudited() throws Exception {
        String buyer = account("BUYER", "ACTIVE", "BUYER");
        String staff = account("STAFF", "ACTIVE", "OPS_ADMIN");
        String other = account("STAFF", "ACTIVE", "OPS_ADMIN");
        String unknown = UUID.randomUUID().toString();

        assertProblem(revoke(admin, buyer, assignmentOf(buyer)), 409, "INVALID_STATUS_TRANSITION");
        assertProblem(revoke(admin, unknown, assignmentOf(staff)), 404, "NOT_FOUND");
        assertProblem(revoke(admin, staff, assignmentOf(other)), 404, "NOT_FOUND");
        assertProblem(send("POST", admin, "/accounts/" + staff + "/roles/not-a-uuid/revoke",
                Map.of("reason", REASON)), 400, "INVALID_REQUEST");
        assertProblem(send("POST", admin, "/accounts/" + staff + "/roles/" + assignmentOf(staff) + "/revoke",
                Map.of("reason", "abcd")), 400, "INVALID_REQUEST");

        assertThat(List.of(rows.roles(buyer), rows.roles(staff), rows.roles(other))).containsOnly(1);
        assertThat(audit("ROLE_REVOKE", buyer)).containsExactly("DENIED:INVALID_STATUS_TRANSITION");
        assertThat(audit("ROLE_REVOKE", unknown)).containsExactly("DENIED:NOT_FOUND");
        assertThat(audit("ROLE_REVOKE", staff)).containsExactly("DENIED:NOT_FOUND");
    }

    @Test
    void theLastSuperAdminGets403ForTheirOwnRole() throws Exception {
        double before = denied("SELF_ROLE_CHANGE_FORBIDDEN");

        assertProblem(revoke(admin, admin, assignmentOf(admin)), 403, "SELF_ROLE_CHANGE_FORBIDDEN");

        assertThat(rows.roles(admin)).isEqualTo(1);
        assertThat(audit("ROLE_REVOKE", admin)).containsExactly("DENIED:SELF_ROLE_CHANGE_FORBIDDEN");
        assertThat(denied("SELF_ROLE_CHANGE_FORBIDDEN")).isEqualTo(before + 1);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACTIVE", "DISABLED"})
    void withdrawingSuperAdminFromSomeoneElseWarns(String status) throws Exception {
        String other = account("STAFF", status, "SUPER_ADMIN");
        assertThat(ok(revoke(admin, other, assignmentOf(other))).get("warnings").valueStream().map(JsonNode::asString))
                .containsExactly("CHECK_REMAINING_SUPER_ADMIN_LOGIN");
    }

    @Test
    void twoSuperAdminsWithdrawingEachOtherLeaveOne() throws Exception {
        String other = account("STAFF", "ACTIVE", "SUPER_ADMIN");

        List<HttpResponse<String>> responses = whileLocked(null,
                revokeRequest(admin, other, assignmentOf(other)), revokeRequest(other, admin, assignmentOf(admin)));

        ok(responses.get(0));
        assertProblem(responses.get(1), 409, "LAST_SUPER_ADMIN");
        assertThat(rows.roles(admin)).isEqualTo(1);
        assertThat(rows.roles(other)).isZero();
        assertThat(audit("ROLE_REVOKE", admin)).containsExactly("DENIED:LAST_SUPER_ADMIN");
    }

    /** One withdraws the role while the other disables the account: both must use the same lock. */
    @Test
    void withdrawingAndDisablingAtTheSameTimeLeaveOne() throws Exception {
        String other = account("STAFF", "ACTIVE", "SUPER_ADMIN");

        List<HttpResponse<String>> responses = whileLocked(null,
                revokeRequest(admin, other, assignmentOf(other)),
                request("POST", other, "/accounts/" + admin + "/disable", Map.of("reason", REASON)));

        ok(responses.get(0));
        assertProblem(responses.get(1), 409, "LAST_SUPER_ADMIN");
    }

    // ---- Administrators who lose their rights while they wait ----

    @Test
    void anAdminWhoLosesTheRoleWhileWaitingChangesNothing() throws Exception {
        String second = account("STAFF", "ACTIVE", "SUPER_ADMIN");
        String staff = account("STAFF", "ACTIVE", "OPS_ADMIN");
        String fresh = account("STAFF", "ACTIVE");
        String clerk = role("SHIPPING_CLERK", "order:read");

        List<HttpResponse<String>> responses = whileLocked(
                "DELETE FROM mercato_iam.account_roles WHERE account_id = '" + second + "'",
                assignRequest(second, fresh, SUPER_ADMIN),
                revokeRequest(second, staff, assignmentOf(staff)),
                replaceRequest(second, clerk, 1, "order:ship"),
                request("POST", second, "/roles", createBody("OTHER_CLERK", "order:read")));

        for (HttpResponse<String> response : responses) {
            assertProblem(response, 403, "FORBIDDEN");
        }
        assertThat(rows.roles(fresh)).isZero();
        assertThat(rows.roles(staff)).isEqualTo(1);
        assertThat(permissionsOf("SHIPPING_CLERK")).containsExactly("order:read");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mercato_iam.roles WHERE role_code = 'OTHER_CLERK'",
                Integer.class)).isZero();
        assertThat(audit("ROLE_ASSIGN", fresh)).containsExactly("DENIED:FORBIDDEN");
        assertThat(audit("ROLE_REVOKE", staff)).containsExactly("DENIED:FORBIDDEN");
        assertThat(audit("ROLE_PERMISSIONS_REPLACE", clerk)).containsExactly("DENIED:FORBIDDEN");
    }

    @Test
    void anAdminDisabledWhileWaitingCannotAssign() throws Exception {
        String second = account("STAFF", "ACTIVE", "SUPER_ADMIN");
        String staff = account("STAFF", "ACTIVE");
        assertProblem(whileLocked(
                "UPDATE mercato_iam.accounts SET status = 'DISABLED' WHERE account_id = '" + second + "'",
                assignRequest(second, staff, SUPER_ADMIN)).getFirst(), 403, "ACCOUNT_NOT_ACTIVE");
        assertThat(rows.roles(staff)).isZero();
    }

    @Test
    void anAdminGivenTheRoleWhileWaitingCannotChangeItsPermissions() throws Exception {
        String clerk = role("SHIPPING_CLERK", "order:read");
        assertProblem(whileLocked("""
                INSERT INTO mercato_iam.account_roles
                    (assignment_id, account_id, realm_type, role_id, scope_type, granted_by, created_at)
                VALUES (gen_random_uuid(), '%s', 'STAFF', '%s', 'PLATFORM', 'SYSTEM', now())
                """.formatted(admin, clerk), replaceRequest(admin, clerk, 1, "order:ship")).getFirst(),
                403, "SELF_ROLE_CHANGE_FORBIDDEN");
        assertThat(permissionsOf("SHIPPING_CLERK")).containsExactly("order:read");
    }

    // ---- Creating roles ----

    @Test
    void aCreatedRoleCanBeAssignedAndGrantsExactlyItsPermissions() throws Exception {
        double before = changed("ROLE_CREATE");
        HttpResponse<String> response = send(createRequest("SHIPPING_CLERK", "order:ship", "iam:self:read", "order:read"));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        JsonNode role = json(response);
        String roleId = role.get("roleId").asString();
        assertThat(role).isEqualTo(objectMapper.readTree("""
                {"roleId": "%s", "roleCode": "SHIPPING_CLERK", "displayName": "出貨人員", "realmType": "STAFF",
                 "scopeType": "PLATFORM", "system": false,
                 "permissionCodes": ["iam:self:read", "order:read", "order:ship"], "version": 1}
                """.formatted(roleId)));
        assertThat(jdbc.queryForMap("""
                SELECT resource_id, reason, before_state::text AS before, after_state AS after
                FROM mercato_iam.audit_logs WHERE action = 'ROLE_CREATE' AND outcome = 'SUCCESS' AND resource_id = ?
                """, roleId)).containsEntry("before", null).containsEntry("reason", REASON)
                .extractingByKey("after").asString().contains("SHIPPING_CLERK", "order:ship", "\"version\": 1");
        assertThat(changed("ROLE_CREATE")).isEqualTo(before + 1);

        String staff = account("STAFF", "ACTIVE");
        assertThat(assign(admin, staff, roleId).statusCode()).isEqualTo(201);
        JsonNode me = ok(get(staff, "/api/v1/admin/me"));
        assertThat(strings(me.get("permissions")))
                .containsExactlyInAnyOrder("iam:self:read", "order:read", "order:ship");
        assertProblem(get(staff, IAM + "/roles"), 403, "FORBIDDEN");
    }

    @Test
    void aTakenRoleCodeIsRefusedEvenIfBothRequestsArriveTogether() throws Exception {
        assertProblem(send(createRequest("OPS_ADMIN", "order:read")), 409, "ROLE_CODE_EXISTS");
        assertProblem(send(createRequest("SUPER_ADMIN", "order:read")), 409, "ROLE_CODE_EXISTS");
        int before = audit("ROLE_CREATE", "NIGHT_CLERK").size();

        List<HttpResponse<String>> responses = whileLocked(null,
                createRequest("NIGHT_CLERK", "order:read"), createRequest("NIGHT_CLERK", "order:ship"));

        assertThat(responses.get(0).statusCode()).isEqualTo(201);
        assertProblem(responses.get(1), 409, "ROLE_CODE_EXISTS");
        assertThat(permissionsOf("NIGHT_CLERK")).containsExactly("order:read");
        assertThat(audit("ROLE_CREATE", "NIGHT_CLERK")).hasSize(before + 1).last()
                .isEqualTo("DENIED:ROLE_CODE_EXISTS");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            "roleCode           | REQUIRED       | -              | 出貨 | order:read",
            "roleCode           | INVALID_FORMAT | AB             | 出貨 | order:read",
            "roleCode           | INVALID_FORMAT | shipping       | 出貨 | order:read",
            "roleCode           | INVALID_FORMAT | 1CLERK         | 出貨 | order:read",
            "roleCode           | INVALID_VALUE  | ADMIN          | 出貨 | order:read",
            "roleCode           | INVALID_VALUE  | OPERATOR       | 出貨 | order:read",
            "roleCode           | INVALID_VALUE  | SYSTEM         | 出貨 | order:read",
            "roleCode           | INVALID_VALUE  | NONE           | 出貨 | order:read",
            "roleCode           | INVALID_VALUE  | KEYCLOAK_ADMIN | 出貨 | order:read",
            "displayName        | REQUIRED       | SOME_CLERK     | -    | order:read",
            "permissionCodes    | REQUIRED       | SOME_CLERK     | 出貨 | -",
            "permissionCodes[1] | INVALID_VALUE  | SOME_CLERK     | 出貨 | order:read,order:fly",
            "permissionCodes[1] | INVALID_VALUE  | SOME_CLERK     | 出貨 | order:read,order:read",
            // Invalid input comes before the reserved permission.
            "permissionCodes[1] | INVALID_VALUE  | SOME_CLERK     | 出貨 | iam:role:manage,order:fly"
    })
    void invalidRolesAre400(String field, String code, String roleCode, String displayName, String permissions)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("roleCode", roleCode);
        body.put("displayName", displayName);
        body.put("permissionCodes", permissions == null ? List.of() : List.of(permissions.split(",")));
        body.put("reason", REASON);
        assertInvalidField(send("POST", admin, "/roles", body), field, code);
    }

    @ParameterizedTest
    @ValueSource(strings = {"cart:own:manage", "checkout:own:create", "order:own:read", "order:own:cancel",
            "order:own:confirm_receipt", "payment:own:create", "payment:own:read"})
    void buyerPermissionsRejectTheWholeStaffChangeBeforeAnyWrite(String buyerPermission) throws Exception {
        String clerk = role("SHIPPING_CLERK", "payment:refund:read");
        assertInvalidField(send(createRequest("OTHER_CLERK", "order:read", buyerPermission)),
                "permissionCodes[1]", "INVALID_VALUE");
        assertInvalidField(send(replaceRequest(admin, clerk, 1, "payment:refund:retry", buyerPermission)),
                "permissionCodes[1]", "INVALID_VALUE");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM mercato_iam.roles WHERE role_code = 'OTHER_CLERK'",
                Integer.class)).isZero();
        assertThat(permissionsOf("SHIPPING_CLERK")).containsExactly("payment:refund:read");
        assertThat(audit("ROLE_PERMISSIONS_REPLACE", clerk)).isEmpty();
        ok(send(replaceRequest(admin, clerk, 1, "payment:refund:retry")));
        assertThat(permissionsOf("SHIPPING_CLERK")).containsExactly("payment:refund:retry");
        assertThat(send(createRequest("OTHER_CLERK", "payment:reconciliation:run")).statusCode()).isEqualTo(201);
        assertThat(permissionsOf("OTHER_CLERK")).containsExactly("payment:reconciliation:run");
    }

    @Test
    void theLengthOfRoleCodeAndDisplayNameIsLimited() throws Exception {
        String longest = "A".repeat(64);
        Map<String, Object> body = new LinkedHashMap<>(createBody(longest, "order:read"));
        body.put("displayName", "\uD83D\uDE00".repeat(128));
        assertThat(send("POST", admin, "/roles", body).statusCode()).isEqualTo(201);

        body.put("displayName", "x".repeat(129));
        assertInvalidField(send("POST", admin, "/roles", body), "displayName", "TOO_LONG");
        body.put("displayName", "a\u0000b");
        assertInvalidField(send("POST", admin, "/roles", body), "displayName", "INVALID_FORMAT");
        assertInvalidField(send(createRequest(longest + "A", "order:read")), "roleCode", "INVALID_FORMAT");
        assertInvalidField(send(createRequest("SOME_CLERK", "order:read\u0000")), "permissionCodes[0]", "INVALID_VALUE");
    }

    // ---- Changing what a role permits ----

    @ParameterizedTest
    @ValueSource(strings = {
            "iam:role:manage", "iam:account:create", "iam:account:disable", "iam:account:suspend", "iam:account:unlock",
            "payment:refund:manual_settle"})
    void reservedPermissionsAreRefusedAsAWholeAndAudited(String reserved) throws Exception {
        String clerk = role("SHIPPING_CLERK", "order:read");
        int before = audit("ROLE_CREATE", "OTHER_CLERK").size();

        assertProblem(send(createRequest("OTHER_CLERK", "order:read", reserved)), 409, "RESERVED_PERMISSION");
        assertProblem(send(replaceRequest(admin, clerk, 1, "payment:refund:retry", reserved)), 409, "RESERVED_PERMISSION");

        assertThat(permissionsOf("OTHER_CLERK")).isEmpty();
        assertThat(permissionsOf("SHIPPING_CLERK")).containsExactly("order:read");
        assertThat(audit("ROLE_CREATE", "OTHER_CLERK")).hasSize(before + 1).last()
                .isEqualTo("DENIED:RESERVED_PERMISSION");
        assertThat(audit("ROLE_PERMISSIONS_REPLACE", clerk)).containsExactly("DENIED:RESERVED_PERMISSION");
        assertThat(jdbc.queryForObject("""
                SELECT metadata -> 'permissionCodes' ->> 0 FROM mercato_iam.audit_logs
                WHERE action = 'ROLE_PERMISSIONS_REPLACE' AND resource_id = ?
                """, String.class, clerk)).as("what was attempted").isEqualTo(reserved);
    }

    @Test
    void replacingPermissionsTakesEffectAtOnceAndRaisesTheVersion() throws Exception {
        String clerk = role("SHIPPING_CLERK", "iam:self:read", "order:read");
        String staff = account("STAFF", "ACTIVE", "SHIPPING_CLERK");
        assertThat(get(staff, "/api/v1/admin/me").statusCode()).isEqualTo(200);

        JsonNode role = ok(send(replaceRequest(admin, clerk, 1, "order:ship", "order:read")));

        assertThat(role.get("version").asLong()).isEqualTo(2);
        assertThat(strings(role.get("permissionCodes"))).containsExactly("order:read", "order:ship");
        assertProblem(get(staff, "/api/v1/admin/me"), 403, "FORBIDDEN");
        Map<String, Object> audit = jdbc.queryForMap("""
                SELECT before_state::text AS before, after_state::text AS after FROM mercato_iam.audit_logs
                WHERE action = 'ROLE_PERMISSIONS_REPLACE' AND resource_type = 'role' AND resource_id = ?
                """, clerk);
        assertThat(objectMapper.readTree((String) audit.get("before"))).isEqualTo(objectMapper.readTree("""
                {"roleCode": "SHIPPING_CLERK", "permissionCodes": ["iam:self:read", "order:read"], "version": 1}"""));
        assertThat(objectMapper.readTree((String) audit.get("after"))).isEqualTo(objectMapper.readTree("""
                {"roleCode": "SHIPPING_CLERK", "permissionCodes": ["order:read", "order:ship"], "version": 2}"""));

        JsonNode emptied = ok(send(replaceRequest(admin, clerk, 2)));
        assertThat(emptied.get("version").asLong()).isEqualTo(3);
        assertThat(emptied.get("permissionCodes").size()).isZero();
        assertThat(permissionsOf("SHIPPING_CLERK")).isEmpty();
    }

    @Test
    void aStaleVersionIsAConflictAndOnlyOneOfTwoSimultaneousChangesWins() throws Exception {
        String clerk = role("SHIPPING_CLERK", "order:read");

        List<HttpResponse<String>> responses = whileLocked(null,
                replaceRequest(admin, clerk, 1, "order:ship"), replaceRequest(admin, clerk, 1, "order:cancel"));

        ok(responses.get(0));
        assertProblem(responses.get(1), 409, "VERSION_CONFLICT");
        assertProblem(send(replaceRequest(admin, clerk, 3, "order:cancel")), 409, "VERSION_CONFLICT");
        assertThat(permissionsOf("SHIPPING_CLERK")).containsExactly("order:ship");
        assertThat(audit("ROLE_PERMISSIONS_REPLACE", clerk))
                .containsExactly("SUCCESS:", "DENIED:VERSION_CONFLICT", "DENIED:VERSION_CONFLICT");
    }

    /** Each request breaks every rule that comes after the expected one. */
    @Test
    void theFirstBrokenRuleDecides() throws Exception {
        String unknown = UUID.randomUUID().toString();
        String clerk = role("SHIPPING_CLERK", "order:read");

        assertInvalidField(send(replaceRequest(admin, unknown, 9, "iam:role:manage", "order:fly")),
                "permissionCodes[1]", "INVALID_VALUE");
        assertProblem(send(replaceRequest(admin, unknown, 9, "iam:role:manage")), 404, "NOT_FOUND");
        assertProblem(send(replaceRequest(admin, SUPER_ADMIN, 9, "iam:role:manage")), 403, "SELF_ROLE_CHANGE_FORBIDDEN");
        assertProblem(send(replaceRequest(admin, BUYER, 9, "iam:role:manage")), 409, "SYSTEM_ROLE_IMMUTABLE");
        assertProblem(send(replaceRequest(admin, clerk, 9, "iam:role:manage")), 409, "RESERVED_PERMISSION");
        assertProblem(send(replaceRequest(admin, clerk, 9, "order:ship")), 409, "VERSION_CONFLICT");

        assertThat(audit("ROLE_PERMISSIONS_REPLACE", unknown)).containsExactly("DENIED:NOT_FOUND");
        assertThat(audit("ROLE_PERMISSIONS_REPLACE", SUPER_ADMIN))
                .containsExactly("DENIED:SELF_ROLE_CHANGE_FORBIDDEN");
        assertThat(audit("ROLE_PERMISSIONS_REPLACE", BUYER)).containsExactly("DENIED:SYSTEM_ROLE_IMMUTABLE");
        assertThat(audit("ROLE_PERMISSIONS_REPLACE", clerk))
                .containsExactly("DENIED:RESERVED_PERMISSION", "DENIED:VERSION_CONFLICT");
    }

    @Test
    void aRoleOneHoldsCannotBeChangedEvenIfItIsNoSystemRole() throws Exception {
        String second = account("STAFF", "ACTIVE", "SUPER_ADMIN", "OPS_ADMIN");
        assertProblem(send(replaceRequest(second, OPS_ADMIN, 1, "order:read")), 403, "SELF_ROLE_CHANGE_FORBIDDEN");
    }

    @Test
    void invalidReplacementsAre400() throws Exception {
        String clerk = role("SHIPPING_CLERK", "order:read");
        String path = "/roles/" + clerk + "/permissions";
        assertInvalidField(send("PUT", admin, path, Map.of("permissionCodes", List.of(), "reason", REASON)),
                "expectedVersion", "REQUIRED");
        assertInvalidField(send("PUT", admin, path, Map.of("expectedVersion", 1, "reason", REASON)),
                "permissionCodes", "REQUIRED");
        assertInvalidField(send(replaceRequest(admin, clerk, 0)), "expectedVersion", "INVALID_VALUE");
        assertInvalidField(send("PUT", admin, path, Map.of("permissionCodes", List.of(), "expectedVersion", 1)),
                "reason", "REQUIRED");
        assertInvalidField(send("PUT", admin, path, Map.of(
                "permissionCodes", Arrays.asList((String) null), "expectedVersion", 1, "reason", REASON)),
                "permissionCodes[0]", "INVALID_VALUE");
        assertProblem(send("PUT", admin, "/roles/not-a-uuid/permissions", Map.of(
                "permissionCodes", List.of(), "expectedVersion", 1, "reason", REASON)), 400, "INVALID_REQUEST");
        assertThat(audit("ROLE_PERMISSIONS_REPLACE", clerk)).isEmpty();
    }

    /** Role, permissions, assignment and audit entry commit together or not at all. */
    @Test
    void nothingIsChangedIfTheAuditEntryCannotBeWritten() throws Exception {
        String staff = account("STAFF", "ACTIVE", "OPS_ADMIN");
        String clerk = role("SHIPPING_CLERK", "order:read");
        jdbc.execute("""
                CREATE FUNCTION mercato_iam.test_fail() RETURNS trigger LANGUAGE plpgsql
                AS $$ BEGIN RAISE EXCEPTION 'test failure'; END; $$
                """);
        jdbc.execute("CREATE TRIGGER trg_test_fail BEFORE INSERT ON mercato_iam.audit_logs"
                + " FOR EACH ROW EXECUTE FUNCTION mercato_iam.test_fail()");
        try {
            assertProblem(assign(admin, staff, clerk), 500, "INTERNAL_ERROR");
            assertProblem(revoke(admin, staff, assignmentOf(staff)), 500, "INTERNAL_ERROR");
            assertProblem(send(createRequest("OTHER_CLERK", "order:read")), 500, "INTERNAL_ERROR");
            assertProblem(send(replaceRequest(admin, clerk, 1, "order:ship")), 500, "INTERNAL_ERROR");
            // A refusal is still answered as such.
            assertProblem(assign(admin, admin, clerk), 403, "SELF_ROLE_CHANGE_FORBIDDEN");
        } finally {
            jdbc.execute("DROP FUNCTION mercato_iam.test_fail() CASCADE");
        }
        assertThat(rows.roles(staff)).isEqualTo(1);
        assertThat(ok(get(admin, IAM + "/roles")).get("items").size()).isEqualTo(4);
        assertThat(permissionsOf("SHIPPING_CLERK")).containsExactly("order:read");
    }

    // ---- Reading ----

    @Test
    void rolesArePagedWithTheirPermissionsAndVersion() throws Exception {
        role("AAA_EMPTY");

        JsonNode first = ok(get(admin, IAM + "/roles?size=3"));
        assertThat(first.get("items").valueStream().map(role -> role.get("roleCode").asString()))
                .containsExactly("AAA_EMPTY", "BUYER", "OPS_ADMIN");
        assertThat(first.get("items").get(0).get("permissionCodes").size()).isZero();
        assertThat(first.get("items").get(1).get("system").asBoolean()).isTrue();
        JsonNode operations = first.get("items").get(2);
        assertThat(operations.propertyNames()).containsExactlyInAnyOrder("roleId", "roleCode", "displayName",
                "realmType", "scopeType", "system", "permissionCodes", "version");
        assertThat(strings(operations.get("permissionCodes"))).hasSize(17).isSorted()
                .contains("order:ship", "inventory:stock:read", "inventory:stock:adjust");
        assertThat(first.get("hasMore").asBoolean()).isTrue();

        JsonNode second = ok(get(admin, IAM + "/roles?size=3&cursor=" + first.get("nextCursor").asString()));
        assertThat(second.get("items").valueStream().map(role -> role.get("roleCode").asString()))
                .containsExactly("SUPER_ADMIN");
        assertThat(second.get("hasMore").asBoolean()).isFalse();
        assertThat(second.get("nextCursor").isNull()).isTrue();
    }

    @Test
    void permissionsArePagedAndShowWhichAreReserved() throws Exception {
        List<JsonNode> all = new ArrayList<>();
        String cursor = "";
        for (int page = 0; page < 4; page++) {
            JsonNode body = ok(get(admin, IAM + "/permissions?size=10" + cursor));
            body.get("items").forEach(all::add);
            assertThat(body.get("hasMore").asBoolean()).isEqualTo(page < 3);
            cursor = "&cursor=" + body.get("nextCursor").asString("");
        }
        assertThat(all).hasSize(34).doesNotHaveDuplicates();
        assertThat(all).extracting(permission -> permission.get("permissionCode").asString())
                .containsOnlyOnce("inventory:stock:read", "order:own:confirm_receipt",
                        "payment:own:create", "payment:refund:manual_settle");
        assertThat(all.getFirst().propertyNames())
                .containsExactlyInAnyOrder("permissionCode", "description", "reserved");
        assertThat(all.stream().filter(permission -> permission.get("reserved").asBoolean())
                .map(permission -> permission.get("permissionCode").asString())).containsExactlyInAnyOrder(
                "iam:role:manage", "iam:account:create", "iam:account:disable", "iam:account:suspend",
                "iam:account:unlock", "payment:refund:manual_settle");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "/roles?size=0", "/roles?size=101", "/roles?cursor=*", "/permissions?size=0",
            // perm:order:read, which is a cursor of the other list
            "/roles?cursor=cGVybTpvcmRlcjpyZWFk",
            // role:a\0
            "/roles?cursor=cm9sZTphAA"
    })
    void invalidPagesAre400(String path) throws Exception {
        assertProblem(get(admin, IAM + path), 400, "INVALID_REQUEST");
    }

    @Test
    void onlySuperAdminsMayUseTheApi() throws Exception {
        String operator = account("STAFF", "ACTIVE", "OPS_ADMIN");
        String staff = account("STAFF", "ACTIVE", "OPS_ADMIN");
        String clerk = role("SHIPPING_CLERK", "order:read");

        assertProblem(get(operator, IAM + "/roles"), 403, "FORBIDDEN");
        assertProblem(get(operator, IAM + "/permissions"), 403, "FORBIDDEN");
        assertProblem(assign(operator, staff, clerk), 403, "FORBIDDEN");
        assertProblem(revoke(operator, staff, assignmentOf(staff)), 403, "FORBIDDEN");
        assertProblem(send("POST", operator, "/roles", createBody("OTHER_CLERK", "order:read")), 403, "FORBIDDEN");
        assertProblem(send(replaceRequest(operator, clerk, 1, "order:ship")), 403, "FORBIDDEN");
        assertThat(rows.audits("HTTP_ACCESS_DENIED", operator)).isEqualTo(6);
        assertThat(rows.roles(staff)).isEqualTo(1);

        String buyer = account("BUYER", "ACTIVE", "BUYER");
        assertProblem(TestTokens.get(port, IAM + "/roles", TestTokens.buyer(buyer)), 403, "FORBIDDEN");
        assertProblem(TestTokens.get(port, IAM + "/roles", null), 401, "UNAUTHENTICATED");
    }

    // ---- Helpers ----

    /**
     * Sends the requests one after another while the SUPER_ADMIN role is locked, so that they queue in this order,
     * then runs {@code sql} and releases the lock.
     */
    private List<HttpResponse<String>> whileLocked(String sql, HttpRequest... requests) throws Exception {
        List<CompletableFuture<HttpResponse<String>>> responses = new ArrayList<>();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute(LOCK_SUPER_ADMIN);
            for (HttpRequest request : requests) {
                responses.add(sendAsync(request));
                awaitWaiting(responses.size());
            }
            if (sql != null) {
                statement.execute(sql);
            }
            connection.commit();
        }
        return responses.stream().map(CompletableFuture::join).toList();
    }

    private void awaitWaiting(int expected) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (jdbc.queryForObject(
                "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'", Integer.class) < expected) {
            assertThat(Instant.now()).as("requests waiting for the lock").isBefore(deadline);
            Thread.sleep(20);
        }
    }

    private String account(String realm, String status, String... roles) {
        String accountId = UUID.randomUUID().toString();
        rows.create(accountId, realm, status, roles);
        return accountId;
    }

    private String role(String roleCode, String... permissions) {
        String roleId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO mercato_iam.roles (role_id, role_code, realm_type, scope_type, display_name, is_system,
                    allows_reserved, version, created_at, updated_at)
                VALUES (?::uuid, ?, 'STAFF', 'PLATFORM', 'Test Role', FALSE, FALSE, 1, now(), now())
                """, roleId, roleCode);
        for (String permission : permissions) {
            jdbc.update("""
                    INSERT INTO mercato_iam.role_permissions
                        (role_id, permission_code, allows_reserved, is_reserved, created_at)
                    VALUES (?::uuid, ?, FALSE, FALSE, now())
                    """, roleId, permission);
        }
        return roleId;
    }

    private String assignmentOf(String accountId) {
        return jdbc.queryForObject("SELECT assignment_id::text FROM mercato_iam.account_roles WHERE account_id = ?",
                String.class, accountId);
    }

    private List<String> permissionsOf(String roleCode) {
        return jdbc.queryForList("""
                SELECT permission_code FROM mercato_iam.role_permissions JOIN mercato_iam.roles USING (role_id)
                WHERE role_code = ? ORDER BY permission_code
                """, String.class, roleCode);
    }

    /** Each entry as {@code outcome:errorCode}. Entries of earlier tests stay, because nobody can delete them. */
    private List<String> audit(String action, String resourceId) {
        return jdbc.queryForList("""
                SELECT outcome || ':' || COALESCE(metadata ->> 'errorCode', '') FROM mercato_iam.audit_logs
                WHERE action = ? AND resource_id = ? ORDER BY created_at, audit_id
                """, String.class, action, resourceId);
    }

    private HttpResponse<String> get(String actor, String path) throws Exception {
        return TestTokens.get(port, path, TestTokens.staff(actor));
    }

    private HttpResponse<String> assign(String actor, String accountId, String roleId) throws Exception {
        return send(assignRequest(actor, accountId, roleId));
    }

    private HttpRequest assignRequest(String actor, String accountId, String roleId) {
        return request("POST", actor, "/accounts/" + accountId + "/roles",
                Map.of("roleId", roleId, "scopeType", "PLATFORM", "reason", REASON));
    }

    private HttpResponse<String> revoke(String actor, String accountId, String assignmentId) throws Exception {
        return send(revokeRequest(actor, accountId, assignmentId));
    }

    private HttpRequest revokeRequest(String actor, String accountId, String assignmentId) {
        return request("POST", actor, "/accounts/" + accountId + "/roles/" + assignmentId + "/revoke",
                Map.of("reason", REASON));
    }

    private HttpRequest createRequest(String roleCode, String... permissions) {
        return request("POST", admin, "/roles", createBody(roleCode, permissions));
    }

    private static Map<String, Object> createBody(String roleCode, String... permissions) {
        return Map.of("roleCode", roleCode, "displayName", " 出貨人員 ", "permissionCodes", List.of(permissions),
                "reason", REASON);
    }

    private HttpRequest replaceRequest(String actor, String roleId, long expectedVersion, String... permissions) {
        return request("PUT", actor, "/roles/" + roleId + "/permissions", Map.of(
                "permissionCodes", List.of(permissions), "expectedVersion", expectedVersion, "reason", REASON));
    }

    private HttpRequest request(String method, String actor, String path, Map<String, Object> body) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + IAM + path))
                .header("Authorization", "Bearer " + TestTokens.staff(actor))
                .header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();
    }

    private HttpResponse<String> send(String method, String actor, String path, Map<String, Object> body)
            throws Exception {
        return send(request(method, actor, path, body));
    }

    private static HttpResponse<String> send(HttpRequest request) throws Exception {
        return HTTP.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private CompletableFuture<HttpResponse<String>> sendAsync(HttpRequest request) {
        return HTTP.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json(response);
    }

    private void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
        assertThat(json(response).get("code").asString()).isEqualTo(code);
    }

    private void assertInvalidField(HttpResponse<String> response, String field, String code) {
        assertProblem(response, 400, "INVALID_REQUEST");
        JsonNode error = json(response).get("details").get("errors").get(0);
        assertThat(error.get("field").asString()).isEqualTo(field);
        assertThat(error.get("code").asString()).isEqualTo(code);
    }

    private JsonNode json(HttpResponse<String> response) {
        return objectMapper.readTree(response.body());
    }

    private static List<String> strings(JsonNode array) {
        return array.valueStream().map(JsonNode::asString).toList();
    }

    private double changed(String action) {
        return meters.get("mercato_iam_role_changed_total").tag("action", action).counter().count();
    }

    private double denied(String code) {
        var counter = meters.find("mercato_iam_access_denied_total").tag("code", code).counter();
        return counter == null ? 0 : counter.count();
    }
}

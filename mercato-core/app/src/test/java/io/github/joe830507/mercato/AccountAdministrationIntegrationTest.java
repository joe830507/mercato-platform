package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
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

/** Account list, details and status changes under {@code /api/v1/admin/iam/accounts}. */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.opentelemetry.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + TestTokens.BUYER_ISSUER,
                "mercato.security.staff.issuer-uri=" + TestTokens.STAFF_ISSUER,
                "mercato.security.authorization-source=database",
                "mercato.iam.admin-api.enabled=true"
        }
)
@Import(TestTokens.Decoders.class)
class AccountAdministrationIntegrationTest {

    private static final String ACCOUNTS = "/api/v1/admin/iam/accounts";
    private static final String REASON = "依工單申請處理";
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

    /** Tests count SUPER_ADMINs, so each one starts with exactly one. */
    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM mercato_iam.keycloak_sync_tasks");
        jdbc.update("DELETE FROM mercato_iam.account_roles");
        jdbc.update("DELETE FROM mercato_iam.accounts");
        rows = new AccountRows(jdbc);
        admin = create("STAFF", "ACTIVE", "SUPER_ADMIN");
    }

    @Test
    void listIsPagedAndFiltered() throws Exception {
        List<String> buyers = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            buyers.addFirst(create("BUYER", i == 0 ? "SUSPENDED" : "ACTIVE", "BUYER"));
            jdbc.update("UPDATE mercato_iam.accounts SET created_at = ?::timestamptz, email = ? WHERE account_id = ?",
                    "2026-01-01T00:00:00.00000" + i + "Z", "User" + i + "@example.invalid", buyers.getFirst());
        }

        List<String> seen = new ArrayList<>();
        String cursor = "";
        for (int page = 0; page < 3; page++) {
            JsonNode body = ok(get("?realmType=BUYER&size=2" + cursor));
            seen.addAll(ids(body));
            assertThat(body.get("hasMore").asBoolean()).isEqualTo(page < 2);
            assertThat(body.get("nextCursor").isNull()).isEqualTo(page == 2);
            cursor = "&cursor=" + body.get("nextCursor").asString("");
        }
        assertThat(seen).isEqualTo(buyers);

        assertThat(ids(ok(get("?realmType=STAFF")))).containsExactly(admin);
        assertThat(ids(ok(get("?realmType=BUYER&status=SUSPENDED")))).containsExactly(buyers.getLast());
        JsonNode byEmail = ok(get("?realmType=BUYER&email="
                + URLEncoder.encode("uSER3@EXAMPLE.invalid", StandardCharsets.UTF_8)));
        assertThat(ids(byEmail)).containsExactly(buyers.get(1));
        assertThat(byEmail.get("items").get(0).propertyNames()).containsExactlyInAnyOrder(
                "accountId", "realmType", "status", "displayName", "email", "createdAt", "updatedAt");
        assertThat(ids(ok(get("?realmType=BUYER&email=user3")))).as("no partial match").isEmpty();
        assertThat(ids(ok(get("?realmType=STAFF&email=user3@example.invalid")))).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "?realmType=ADMIN", "?realmType=BUYER&status=DELETED", "?realmType=BUYER&size=0",
            "?realmType=BUYER&size=101", "?realmType=BUYER&cursor=x", "?realmType=BUYER&email=a%00b",
            // acc:not-a-time|a
            "?realmType=BUYER&cursor=YWNjOm5vdC1hLXRpbWV8YQ"
    })
    void invalidListParametersAreRejected(String query) throws Exception {
        assertProblem(get(query), 400, "INVALID_REQUEST");
    }

    @Test
    void detailShowsRolesAndSyncState() throws Exception {
        String staff = create("STAFF", "ACTIVE", "OPS_ADMIN");

        JsonNode detail = ok(get("/" + staff));
        assertThat(detail.propertyNames()).containsExactlyInAnyOrder(
                "accountId", "realmType", "status", "displayName", "email", "createdAt", "updatedAt",
                "roleAssignments", "version", "keycloakSync");
        assertThat(detail.get("version").asLong()).isEqualTo(1);
        assertThat(detail.get("keycloakSync").asString()).isEqualTo("SYNCED");
        JsonNode role = detail.get("roleAssignments").get(0);
        assertThat(role.propertyNames()).containsExactlyInAnyOrder(
                "assignmentId", "roleId", "roleCode", "scopeType", "scopeId", "createdAt");
        assertThat(role.get("roleCode").asString()).isEqualTo("OPS_ADMIN");
        assertThat(role.get("scopeId").isNull()).isTrue();

        post(staff, "disable", REASON);
        jdbc.update("UPDATE mercato_iam.keycloak_sync_tasks SET pending_since = now() - interval '3 minutes'");
        assertThat(ok(get("/" + staff)).get("keycloakSync").asString()).isEqualTo("DELAYED");
    }

    @Test
    void unknownAccountIs404AndAudited() throws Exception {
        String unknown = UUID.randomUUID().toString();

        assertProblem(get("/" + unknown), 404, "NOT_FOUND");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM mercato_iam.audit_logs
                WHERE action = 'HTTP_NOT_FOUND' AND outcome = 'DENIED' AND resource_id = ?
                """, Integer.class, "GET " + ACCOUNTS + "/" + unknown)).isEqualTo(1);

        assertProblem(post(unknown, "suspend", REASON), 404, "NOT_FOUND");
        assertThat(audit("ACCOUNT_SUSPEND", unknown)).containsExactly("DENIED:NOT_FOUND");
    }

    @Test
    void disablingStaffWritesStatusAuditAndSyncTaskAndBlocksTheNextRequest() throws Exception {
        String staff = create("STAFF", "ACTIVE", "SUPER_ADMIN");
        double before = changed("ACCOUNT_DISABLE");
        assertThat(TestTokens.get(port, "/api/v1/admin/me", TestTokens.staff(staff)).statusCode()).isEqualTo(200);

        JsonNode body = ok(post(staff, "disable", "  " + REASON + "  "));

        assertThat(body.get("status").asString()).isEqualTo("DISABLED");
        assertThat(body.get("version").asLong()).isEqualTo(2);
        assertThat(body.get("keycloakSync").asString()).isEqualTo("PENDING");
        assertThat(body.get("roleAssignments").size()).as("roles are kept").isEqualTo(1);
        assertThat(body.get("warnings").valueStream().map(JsonNode::asString))
                .containsExactly("CHECK_REMAINING_SUPER_ADMIN_LOGIN");
        assertProblem(TestTokens.get(port, "/api/v1/admin/me", TestTokens.staff(staff)), 403, "ACCOUNT_NOT_ACTIVE");

        assertThat(jdbc.queryForMap("""
                SELECT a.actor_id, a.actor_role, a.outcome, a.reason, a.source,
                       a.before_state::text AS before, a.after_state::text AS after, c.ip_address IS NOT NULL AS has_ip
                FROM mercato_iam.audit_logs a LEFT JOIN mercato_iam.audit_client_info c USING (audit_id)
                WHERE a.action = 'ACCOUNT_DISABLE' AND a.resource_type = 'account' AND a.resource_id = ?
                """, staff)).isEqualTo(Map.of(
                "actor_id", admin, "actor_role", "SUPER_ADMIN", "outcome", "SUCCESS", "reason", REASON,
                "source", "MERCATO", "before", "{\"status\": \"ACTIVE\", \"version\": 1}",
                "after", "{\"status\": \"DISABLED\", \"version\": 2}", "has_ip", true));
        assertThat(task(staff)).containsEntry("requested_version", 1L).containsEntry("synced_version", 0L)
                .containsEntry("logout_requested", true).containsEntry("lease_owner", null);
        assertThat(changed("ACCOUNT_DISABLE")).isEqualTo(before + 1);
    }

    @Test
    void repeatedRequestChangesNothing() throws Exception {
        String staff = create("STAFF", "ACTIVE", "SUPER_ADMIN");
        ok(post(staff, "disable", REASON));
        Map<String, Object> task = task(staff);
        double changed = changed("ACCOUNT_DISABLE");

        JsonNode body = ok(post(staff, "disable", REASON));

        assertThat(body.get("status").asString()).isEqualTo("DISABLED");
        assertThat(body.get("version").asLong()).isEqualTo(2);
        assertThat(body.has("warnings")).isFalse();
        assertThat(audit("ACCOUNT_DISABLE", staff)).containsExactly("SUCCESS:");
        assertThat(task(staff)).isEqualTo(task);
        assertThat(changed("ACCOUNT_DISABLE")).isEqualTo(changed);
    }

    @Test
    void enablingStaffRestoresAccessAndStillLogsOutOldSessions() throws Exception {
        String staff = create("STAFF", "ACTIVE", "OPS_ADMIN");
        assertThat(ok(post(staff, "disable", REASON)).has("warnings")).as("not a SUPER_ADMIN").isFalse();
        Object pendingSince = task(staff).get("pending_since");

        JsonNode body = ok(post(staff, "enable", REASON));

        assertThat(body.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(body.get("version").asLong()).isEqualTo(3);
        assertThat(audit("ACCOUNT_ENABLE", staff)).containsExactly("SUCCESS:");
        assertThat(task(staff)).containsEntry("requested_version", 2L).containsEntry("logout_requested", true)
                .containsEntry("pending_since", pendingSince);
        assertThat(TestTokens.get(port, "/api/v1/admin/me", TestTokens.staff(staff)).statusCode()).isEqualTo(200);
    }

    @Test
    void suspendingAndUnsuspendingABuyer() throws Exception {
        String buyer = create("BUYER", "ACTIVE", "BUYER");
        String token = TestTokens.buyer(buyer);
        assertThat(TestTokens.get(port, "/api/v1/me", token).statusCode()).isEqualTo(200);

        assertThat(ok(post(buyer, "suspend", REASON)).get("status").asString()).isEqualTo("SUSPENDED");
        assertProblem(TestTokens.get(port, "/api/v1/me", token), 403, "ACCOUNT_NOT_ACTIVE");
        assertThat(ok(post(buyer, "suspend", REASON)).get("version").asLong()).as("repeated").isEqualTo(2);

        assertThat(ok(post(buyer, "unsuspend", REASON)).get("status").asString()).isEqualTo("ACTIVE");
        assertThat(TestTokens.get(port, "/api/v1/me", token).statusCode()).isEqualTo(200);
        assertThat(ok(post(buyer, "unsuspend", REASON)).get("version").asLong()).as("repeated").isEqualTo(3);

        assertThat(audit("ACCOUNT_SUSPEND", buyer)).containsExactly("SUCCESS:");
        assertThat(audit("ACCOUNT_UNSUSPEND", buyer)).containsExactly("SUCCESS:");
        assertThat(task(buyer)).containsEntry("requested_version", 2L);
    }

    /** The account type is checked before a repeated request, so even an unchanged status is a conflict. */
    @ParameterizedTest
    @CsvSource({
            "BUYER, ACTIVE,      disable,   ACCOUNT_DISABLE",
            "BUYER, ACTIVE,      enable,    ACCOUNT_ENABLE",
            "STAFF, ACTIVE,      suspend,   ACCOUNT_SUSPEND",
            "STAFF, ACTIVE,      unsuspend, ACCOUNT_UNSUSPEND",
            "BUYER, DEACTIVATED, suspend,   ACCOUNT_SUSPEND",
            "BUYER, DEACTIVATED, unsuspend, ACCOUNT_UNSUSPEND"
    })
    void operationsThatDoNotApplyAreRejectedAndAudited(String realm, String status, String operation, String action)
            throws Exception {
        String account = create(realm, status);

        assertProblem(post(account, operation, REASON), 409, "INVALID_STATUS_TRANSITION");

        assertThat(statusOf(account)).isEqualTo(status);
        assertThat(audit(action, account)).containsExactly("DENIED:INVALID_STATUS_TRANSITION");
        assertThat(tasks(account)).isZero();
    }

    @Test
    void theLastActiveSuperAdminCannotBeDisabled() throws Exception {
        create("STAFF", "DISABLED", "SUPER_ADMIN");
        create("STAFF", "ACTIVE", "OPS_ADMIN");

        assertProblem(post(admin, "disable", REASON), 409, "LAST_SUPER_ADMIN");
        assertThat(statusOf(admin)).isEqualTo("ACTIVE");
        assertThat(tasks(admin)).isZero();
        assertThat(audit("ACCOUNT_DISABLE", admin)).containsExactly("DENIED:LAST_SUPER_ADMIN");

        create("STAFF", "ACTIVE", "SUPER_ADMIN");
        assertThat(ok(post(admin, "disable", REASON)).get("status").asString()).as("disabling oneself")
                .isEqualTo("DISABLED");
    }

    @Test
    void twoSuperAdminsDisablingEachOtherLeaveOne() throws Exception {
        String other = create("STAFF", "ACTIVE", "SUPER_ADMIN");
        List<HttpResponse<String>> responses = whileSuperAdminRoleIsLocked(null,
                new Attempt(admin, other, "disable"), new Attempt(other, admin, "disable"));

        ok(responses.get(0));
        assertProblem(responses.get(1), 409, "LAST_SUPER_ADMIN");
        assertThat(statusOf(admin)).isEqualTo("ACTIVE");
        assertThat(statusOf(other)).isEqualTo("DISABLED");
        assertThat(tasks(admin)).isZero();
        assertThat(audit("ACCOUNT_DISABLE", admin)).containsExactly("DENIED:LAST_SUPER_ADMIN");
    }

    /** The same race without holding a lock, so that every order can happen. */
    @Test
    void simultaneousMutualDisablesAlwaysLeaveAnActiveSuperAdmin() throws Exception {
        String other = create("STAFF", "ACTIVE", "SUPER_ADMIN");
        for (int round = 0; round < 30; round++) {
            var first = postAsync(new Attempt(admin, other, "disable"));
            var second = postAsync(new Attempt(other, admin, "disable"));
            assertThat(Stream.of(first.join().statusCode(), second.join().statusCode()).filter(s -> s == 200))
                    .as("round " + round).hasSize(1);
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM mercato_iam.accounts WHERE status = 'ACTIVE'", Integer.class)).isEqualTo(1);
            jdbc.update("UPDATE mercato_iam.accounts SET status = 'ACTIVE'");
        }
    }

    @Test
    void anAdminDisabledWhileWaitingCannotDisableAnother() throws Exception {
        String second = create("STAFF", "ACTIVE", "SUPER_ADMIN");
        String third = create("STAFF", "ACTIVE", "SUPER_ADMIN");
        double before = denied("ACCOUNT_NOT_ACTIVE");

        List<HttpResponse<String>> responses = whileSuperAdminRoleIsLocked(null,
                new Attempt(admin, second, "disable"), new Attempt(second, third, "disable"));

        ok(responses.get(0));
        assertProblem(responses.get(1), 403, "ACCOUNT_NOT_ACTIVE");
        assertThat(statusOf(third)).isEqualTo("ACTIVE");
        assertThat(audit("ACCOUNT_DISABLE", third)).containsExactly("DENIED:ACCOUNT_NOT_ACTIVE");
        assertThat(denied("ACCOUNT_NOT_ACTIVE")).isEqualTo(before + 1);
    }

    @Test
    void anAdminWhoLosesTheRoleWhileWaitingIsForbidden() throws Exception {
        String second = create("STAFF", "ACTIVE", "SUPER_ADMIN", "OPS_ADMIN");
        String staff = create("STAFF", "DISABLED", "OPS_ADMIN");

        List<HttpResponse<String>> responses = whileSuperAdminRoleIsLocked("""
                DELETE FROM mercato_iam.account_roles ar USING mercato_iam.roles r
                WHERE r.role_id = ar.role_id AND r.role_code = 'SUPER_ADMIN' AND ar.account_id = '%s'
                """.formatted(second), new Attempt(second, staff, "enable"));

        assertProblem(responses.getFirst(), 403, "FORBIDDEN");
        assertThat(statusOf(staff)).isEqualTo("DISABLED");
        assertThat(audit("ACCOUNT_ENABLE", staff)).containsExactly("DENIED:FORBIDDEN");
    }

    @Test
    void suspendingABuyerDoesNotWaitForStaffChanges() throws Exception {
        String buyer = create("BUYER", "ACTIVE", "BUYER");
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT 1 FROM mercato_iam.roles WHERE role_code = 'SUPER_ADMIN' FOR UPDATE");
            ok(post(buyer, "suspend", REASON));
            connection.rollback();
        }
    }

    /** Covers both ways into {@code AccountLocks}, and a wait that only happens after its locks are held. */
    @ParameterizedTest
    @CsvSource({
            "STAFF, disable, roles,               role_code,  ACCOUNT_DISABLE",
            "STAFF, disable, accounts,            account_id, ACCOUNT_DISABLE",
            "BUYER, suspend, accounts,            account_id, ACCOUNT_SUSPEND",
            "BUYER, suspend, keycloak_sync_tasks, account_id, ACCOUNT_SUSPEND"
    })
    void aLockThatIsNotReleasedEndsIn503AndChangesNothing(
            String realm, String operation, String table, String column, String action) throws Exception {
        String account = create(realm, "ACTIVE");
        jdbc.update("""
                INSERT INTO mercato_iam.keycloak_sync_tasks
                    (account_id, requested_version, synced_version, logout_requested, unlock_requested,
                     setup_email_requested, attempt_count, next_attempt_at, updated_at)
                VALUES (?, 1, 1, FALSE, FALSE, FALSE, 0, now(), now())
                """, account);
        Map<String, Object> task = task(account);
        String key = table.equals("roles") ? "SUPER_ADMIN" : account;

        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT 1 FROM mercato_iam." + table + " WHERE " + column + " = '" + key + "' FOR UPDATE");
            long start = System.nanoTime();
            HttpResponse<String> response = post(account, operation, REASON);
            Duration waited = Duration.ofNanos(System.nanoTime() - start);
            connection.rollback();

            assertProblem(response, 503, "SERVICE_UNAVAILABLE");
            assertThat(waited).isBetween(Duration.ofMillis(2900), Duration.ofSeconds(6));
        }
        assertThat(jdbc.queryForMap("SELECT status, version FROM mercato_iam.accounts WHERE account_id = ?", account))
                .isEqualTo(Map.of("status", "ACTIVE", "version", 1L));
        assertThat(audit(action, account)).as("neither SUCCESS nor DENIED").isEmpty();
        assertThat(task(account)).isEqualTo(task);

        assertThat(ok(post(account, operation, REASON)).get("version").asLong()).isEqualTo(2);
        assertThat(audit(action, account)).containsExactly("SUCCESS:");
        assertThat(task(account)).containsEntry("requested_version", 2L);
    }

    @Test
    void concurrentIdenticalRequestsChangeTheStatusOnce() throws Exception {
        String buyer = create("BUYER", "ACTIVE", "BUYER");
        List<CompletableFuture<HttpResponse<String>>> requests = Stream.generate(
                () -> postAsync(new Attempt(admin, buyer, "suspend"))).limit(8).toList();
        for (var request : requests) {
            assertThat(ok(request.join()).get("version").asLong()).isEqualTo(2);
        }
        assertThat(audit("ACCOUNT_SUSPEND", buyer)).containsExactly("SUCCESS:");
        assertThat(task(buyer)).containsEntry("requested_version", 1L);
    }

    /** Status, audit entry and sync task commit together or not at all. */
    @ParameterizedTest
    @ValueSource(strings = {"keycloak_sync_tasks", "audit_logs"})
    void nothingIsChangedIfAnyPartFails(String table) throws Exception {
        String buyer = create("BUYER", "ACTIVE", "BUYER");
        jdbc.execute("""
                CREATE FUNCTION mercato_iam.test_fail() RETURNS trigger LANGUAGE plpgsql
                AS $$ BEGIN RAISE EXCEPTION 'test failure'; END; $$
                """);
        jdbc.execute("CREATE TRIGGER trg_test_fail BEFORE INSERT ON mercato_iam." + table
                + " FOR EACH ROW EXECUTE FUNCTION mercato_iam.test_fail()");
        try {
            assertProblem(post(buyer, "suspend", REASON), 500, "INTERNAL_ERROR");
        } finally {
            jdbc.execute("DROP FUNCTION mercato_iam.test_fail() CASCADE");
        }
        assertThat(jdbc.queryForMap("SELECT status, version FROM mercato_iam.accounts WHERE account_id = ?", buyer))
                .isEqualTo(Map.of("status", "ACTIVE", "version", 1L));
        assertThat(audit("ACCOUNT_SUSPEND", buyer)).isEmpty();
        assertThat(tasks(buyer)).isZero();
    }

    @Test
    void reasonIsRequiredAndNeverCut() throws Exception {
        String buyer = create("BUYER", "ACTIVE", "BUYER");

        HttpResponse<String> tooShort = post(buyer, "suspend", " abcd ");
        assertProblem(tooShort, 400, "INVALID_REQUEST");
        JsonNode error = json(tooShort).get("details").get("errors").get(0);
        assertThat(error.get("field").asString()).isEqualTo("reason");
        assertThat(error.get("code").asString()).isEqualTo("TOO_SHORT");
        assertThat(error.get("reason").asString()).isNotBlank();
        assertProblem(post(buyer, "suspend", "x".repeat(501)), 400, "INVALID_REQUEST");
        assertProblem(send(admin, buyer, "suspend", "{}"), 400, "INVALID_REQUEST");
        assertProblem(send(admin, buyer, "suspend", ""), 400, "INVALID_REQUEST");
        assertProblem(send(admin, buyer, "suspend", "{"), 400, "INVALID_REQUEST");
        assertThat(statusOf(buyer)).isEqualTo("ACTIVE");
        assertThat(audit("ACCOUNT_SUSPEND", buyer)).isEmpty();

        // 1000 UTF-16 units, but 500 characters.
        String longest = "\uD83D\uDE00".repeat(500);
        ok(post(buyer, "suspend", longest));
        assertThat(jdbc.queryForObject("SELECT reason FROM mercato_iam.audit_logs WHERE resource_id = ?",
                String.class, buyer)).isEqualTo(longest);
    }

    @ParameterizedTest
    @ValueSource(strings = {"disable", "enable", "suspend", "unsuspend"})
    void onlySuperAdminsMayUseTheApi(String operation) throws Exception {
        String operator = create("STAFF", "ACTIVE", "OPS_ADMIN");
        String buyer = create("BUYER", "ACTIVE", "BUYER");

        assertProblem(TestTokens.get(port, ACCOUNTS + "?realmType=STAFF", TestTokens.staff(operator)), 403, "FORBIDDEN");
        assertProblem(TestTokens.get(port, ACCOUNTS + "/" + admin, TestTokens.staff(operator)), 403, "FORBIDDEN");
        assertProblem(TestTokens.get(port, ACCOUNTS + "/" + buyer, TestTokens.buyer(buyer)), 403, "FORBIDDEN");
        assertProblem(TestTokens.get(port, ACCOUNTS + "?realmType=STAFF", null), 401, "UNAUTHENTICATED");
        assertProblem(send(operator, buyer, operation, "{\"reason\":\"" + REASON + "\"}"), 403, "FORBIDDEN");
        assertThat(rows.audits("HTTP_ACCESS_DENIED", operator)).isEqualTo(3);
        assertThat(statusOf(buyer)).isEqualTo("ACTIVE");
    }

    private record Attempt(String actor, String target, String operation) {
    }

    /**
     * Sends the requests one after another while the role row is locked, so that they queue in this order, then runs
     * {@code sql} and releases the lock.
     */
    private List<HttpResponse<String>> whileSuperAdminRoleIsLocked(String sql, Attempt... attempts) throws Exception {
        List<CompletableFuture<HttpResponse<String>>> requests = new ArrayList<>();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("SELECT 1 FROM mercato_iam.roles WHERE role_code = 'SUPER_ADMIN' FOR UPDATE");
            for (Attempt attempt : attempts) {
                requests.add(postAsync(attempt));
                awaitWaiting(requests.size());
            }
            if (sql != null) {
                statement.execute(sql);
            }
            connection.commit();
        }
        return requests.stream().map(CompletableFuture::join).toList();
    }

    private void awaitWaiting(int expected) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(20));
        while (jdbc.queryForObject(
                "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'", Integer.class) < expected) {
            assertThat(Instant.now()).as("requests waiting for the lock").isBefore(deadline);
            Thread.sleep(20);
        }
    }

    private String create(String realm, String status, String... roles) {
        String accountId = UUID.randomUUID().toString();
        rows.create(accountId, realm, status, roles);
        return accountId;
    }

    private HttpResponse<String> get(String suffix) throws Exception {
        return TestTokens.get(port, ACCOUNTS + suffix, TestTokens.staff(admin));
    }

    private HttpResponse<String> post(String target, String operation, String reason) throws Exception {
        return send(admin, target, operation, objectMapper.writeValueAsString(Map.of("reason", reason)));
    }

    private HttpResponse<String> send(String actor, String target, String operation, String body) throws Exception {
        return HTTP.send(request(actor, target, operation, body), HttpResponse.BodyHandlers.ofString());
    }

    private CompletableFuture<HttpResponse<String>> postAsync(Attempt attempt) {
        return HTTP.sendAsync(request(attempt.actor(), attempt.target(), attempt.operation(),
                "{\"reason\":\"" + REASON + "\"}"), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String actor, String target, String operation, String body) {
        return HttpRequest.newBuilder(URI.create(
                        "http://localhost:" + port + ACCOUNTS + "/" + target + "/" + operation))
                .header("Authorization", "Bearer " + TestTokens.staff(actor))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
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

    private JsonNode json(HttpResponse<String> response) {
        return objectMapper.readTree(response.body());
    }

    private static List<String> ids(JsonNode page) {
        return page.get("items").valueStream().map(item -> item.get("accountId").asString()).toList();
    }

    /** Each entry as {@code outcome:errorCode}. */
    private List<String> audit(String action, String accountId) {
        return jdbc.queryForList("""
                SELECT outcome || ':' || COALESCE(metadata ->> 'errorCode', '') FROM mercato_iam.audit_logs
                WHERE action = ? AND resource_type = 'account' AND resource_id = ? ORDER BY created_at
                """, String.class, action, accountId);
    }

    private String statusOf(String accountId) {
        return jdbc.queryForObject(
                "SELECT status FROM mercato_iam.accounts WHERE account_id = ?", String.class, accountId);
    }

    private Map<String, Object> task(String accountId) {
        return jdbc.queryForMap("SELECT * FROM mercato_iam.keycloak_sync_tasks WHERE account_id = ?", accountId);
    }

    private int tasks(String accountId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM mercato_iam.keycloak_sync_tasks WHERE account_id = ?", Integer.class, accountId);
    }

    private double changed(String action) {
        return meters.get("mercato_iam_account_status_changed_total").tag("action", action).counter().count();
    }

    private double denied(String code) {
        return meters.get("mercato_iam_access_denied_total").tag("code", code).counter().count();
    }
}

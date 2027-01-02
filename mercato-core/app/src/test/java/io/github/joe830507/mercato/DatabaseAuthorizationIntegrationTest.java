package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jooq.ExecuteContext;
import org.jooq.ExecuteListener;
import org.jooq.ExecuteListenerProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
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

/** Requests with {@code mercato.security.authorization-source=database}. */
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
                "mercato.security.authorization-source=database"
        }
)
@Import(TestTokens.Decoders.class)
class DatabaseAuthorizationIntegrationTest {

    private static final AtomicInteger AUTHORIZATION_QUERIES = new AtomicInteger();

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class QueryCounter {

        @Bean
        ExecuteListenerProvider authorizationQueryCounter() {
            return () -> new ExecuteListener() {
                @Override
                public void executeStart(ExecuteContext context) {
                    String sql = context.sql();
                    if (sql != null && sql.startsWith("select") && sql.contains("role_permissions")) {
                        AUTHORIZATION_QUERIES.incrementAndGet();
                    }
                }
            };
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MeterRegistry meters;

    private AccountRows rows;

    @BeforeEach
    void setUp() {
        rows = new AccountRows(jdbc);
    }

    @Test
    void fiftyConcurrentFirstRequestsCreateOneAccount() throws Exception {
        String buyer = newId();
        String token = TestTokens.buyer(buyer, "BUYER");
        CountDownLatch start = new CountDownLatch(1);
        List<Integer> statuses = new ArrayList<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(50)) {
            List<Future<Integer>> requests = new ArrayList<>();
            for (int i = 0; i < 50; i++) {
                requests.add(executor.submit(() -> {
                    start.await();
                    return TestTokens.get(port, "/api/v1/me", token).statusCode();
                }));
            }
            start.countDown();
            for (Future<Integer> request : requests) {
                statuses.add(request.get());
            }
        }

        assertThat(statuses).hasSize(50).containsOnly(200);
        assertThat(rows.accounts(buyer)).isEqualTo(1);
        assertThat(rows.roles(buyer)).isEqualTo(1);
        assertThat(rows.audits("BUYER_ACCOUNT_CREATE", buyer)).isEqualTo(1);
        assertThat(jdbc.queryForMap("""
                SELECT actor_id, actor_role, actor_realm, outcome, after_state ->> 'status' AS status
                FROM mercato_iam.audit_logs WHERE resource_id = ?
                """, buyer))
                .containsEntry("actor_id", "SYSTEM")
                .containsEntry("actor_role", "SYSTEM")
                .containsEntry("actor_realm", "SYSTEM")
                .containsEntry("outcome", "SUCCESS")
                .containsEntry("status", "ACTIVE");
    }

    @Test
    void eachRequestQueriesPermissionsOnce() throws Exception {
        String buyer = newId();
        rows.create(buyer, "BUYER", "ACTIVE", "BUYER");
        String staff = newId();
        rows.create(staff, "STAFF", "ACTIVE", "SUPER_ADMIN");

        // Path rule, @PreAuthorize and ActorContext all apply to these.
        assertQueries(1, 200, "/api/v1/me", TestTokens.buyer(buyer));
        assertQueries(1, 200, "/api/v1/admin/me", TestTokens.staff(staff));
        assertQueries(1, 200, "/api/v1/admin/outbox/events?status=FAILED", TestTokens.staff(staff));
        assertQueries(1, 404, "/api/v1/unknown", TestTokens.buyer(buyer));
    }

    @Test
    void publicPathsAndWrongRealmsAreNeverQueried() throws Exception {
        String suspended = newId();
        rows.create(suspended, "BUYER", "SUSPENDED", "BUYER");
        String token = TestTokens.buyer(suspended, "BUYER");

        assertQueries(0, 200, "/api/v1/products/categories", token);
        assertQueries(0, 200, "/actuator/health", token);
        assertQueries(0, 403, "/api/v1/admin/me", token);
        assertQueries(0, 403, "/api/unconfigured", token);
        assertQueries(0, 403, "/api/v1/me", TestTokens.staff(newId(), "ADMIN"));
        assertQueries(0, 401, "/api/v1/me", null);
    }

    @Test
    void statusChangeAppliesToTheNextRequest() throws Exception {
        String buyer = newId();
        String token = TestTokens.buyer(buyer, "BUYER");
        assertThat(TestTokens.get(port, "/api/v1/me", token).statusCode()).isEqualTo(200);

        jdbc.update("UPDATE mercato_iam.accounts SET status = 'SUSPENDED' WHERE account_id = ?", buyer);
        assertProblem(TestTokens.get(port, "/api/v1/me", token), 403, "ACCOUNT_NOT_ACTIVE");
        assertProblem(TestTokens.get(port, "/api/v1/unknown", token), 403, "ACCOUNT_NOT_ACTIVE");
        assertThat(rows.audits("HTTP_ACCESS_DENIED", buyer)).as("a suspended buyer must not fill the audit log").isZero();

        jdbc.update("UPDATE mercato_iam.accounts SET status = 'ACTIVE' WHERE account_id = ?", buyer);
        assertThat(TestTokens.get(port, "/api/v1/me", token).statusCode()).isEqualTo(200);
    }

    @Test
    void disabledStaffIsDeniedAndAudited() throws Exception {
        String staff = newId();
        rows.create(staff, "STAFF", "DISABLED", "SUPER_ADMIN");

        assertProblem(TestTokens.get(port, "/api/v1/admin/me", TestTokens.staff(staff, "ADMIN")),
                403, "ACCOUNT_NOT_ACTIVE");
        assertThat(jdbc.queryForMap(
                "SELECT actor_role, reason FROM mercato_iam.audit_logs WHERE actor_id = ?", staff))
                .containsEntry("actor_role", "SUPER_ADMIN")
                .containsEntry("reason", "Account is not active");
    }

    @Test
    void withdrawnBuyerRoleIsNotGivenBack() throws Exception {
        String buyer = newId();
        rows.create(buyer, "BUYER", "ACTIVE");

        assertProblem(TestTokens.get(port, "/api/v1/me", TestTokens.buyer(buyer, "BUYER")), 403, "FORBIDDEN");
        assertThat(rows.roles(buyer)).isZero();
    }

    @Test
    void staffWithoutAnAccountIsForbiddenAndNotCreated() throws Exception {
        String staff = newId();

        assertProblem(TestTokens.get(port, "/api/v1/admin/me", TestTokens.staff(staff, "ADMIN")), 403, "FORBIDDEN");
        assertThat(rows.accounts(staff)).isZero();
    }

    @Test
    void buyerWithUnverifiedEmailIsForbiddenAndNotCreated() throws Exception {
        String buyer = newId();

        assertProblem(TestTokens.get(port, "/api/v1/me", TestTokens.unverifiedBuyer(buyer)), 403, "FORBIDDEN");
        assertThat(rows.accounts(buyer)).isZero();
    }

    @Test
    void databaseRolesDecideAndTokenRolesAreIgnored() throws Exception {
        String staff = newId();
        rows.create(staff, "STAFF", "ACTIVE", "OPS_ADMIN");
        String token = TestTokens.staff(staff, "ADMIN");

        assertThat(TestTokens.get(port, "/api/v1/admin/outbox/events?status=FAILED", token).statusCode()).isEqualTo(200);
        assertProblem(TestTokens.get(port, "/api/v1/admin/audit-logs", token), 403, "FORBIDDEN");
        assertThat(jdbc.queryForObject(
                "SELECT actor_role FROM mercato_iam.audit_logs WHERE actor_id = ?", String.class, staff))
                .isEqualTo("OPS_ADMIN");
    }

    @Test
    void meReturnsTheAccountOfTheCaller() throws Exception {
        String buyer = newId();
        JsonNode created = json(TestTokens.get(port, "/api/v1/me", TestTokens.buyer(buyer)));
        assertThat(created.propertyNames())
                .containsExactlyInAnyOrder("accountId", "displayName", "realm", "roles", "permissions");
        assertThat(created.get("accountId").asString()).isEqualTo(buyer);
        assertThat(created.get("displayName").isNull()).isTrue();
        assertThat(created.get("realm").asString()).isEqualTo("mercato-buyer");
        assertThat(created.get("roles").valueStream().map(JsonNode::asString)).containsExactly("BUYER");
        assertThat(created.get("permissions").valueStream().map(JsonNode::asString)).containsExactly(
                "cart:own:manage", "checkout:own:create", "iam:self:read", "iam:self:revoke_sessions",
                "order:own:cancel", "order:own:confirm_receipt", "order:own:read",
                "payment:own:create", "payment:own:read");

        String staff = newId();
        rows.create(staff, "STAFF", "ACTIVE", "SUPER_ADMIN", "OPS_ADMIN");
        JsonNode admin = json(TestTokens.get(port, "/api/v1/admin/me", TestTokens.staff(staff)));
        assertThat(admin.get("displayName").asString()).isEqualTo("Test Account");
        assertThat(admin.get("realm").asString()).isEqualTo("mercato-staff");
        assertThat(admin.get("roles").valueStream().map(JsonNode::asString)).containsExactly("OPS_ADMIN", "SUPER_ADMIN");
        assertThat(admin.get("permissions").valueStream().map(JsonNode::asString)).contains("iam:role:manage");
    }

    @Test
    void onlyDenialsOnAdminPathsAreAudited() throws Exception {
        String buyer = newId();
        rows.create(buyer, "BUYER", "ACTIVE");
        double before = forbidden();

        assertProblem(TestTokens.get(port, "/api/v1/me", TestTokens.buyer(buyer)), 403, "FORBIDDEN");
        assertProblem(TestTokens.get(port, "/api/unconfigured", TestTokens.buyer(buyer)), 403, "FORBIDDEN");
        assertThat(rows.audits("HTTP_ACCESS_DENIED", buyer)).isZero();

        assertProblem(TestTokens.get(port, "/api/v1/admin/me", TestTokens.buyer(buyer)), 403, "FORBIDDEN");
        assertThat(rows.audits("HTTP_ACCESS_DENIED", buyer)).as("a buyer probing the back office").isEqualTo(1);
        assertThat(forbidden()).isEqualTo(before + 3);
    }

    @Test
    void auditRecordsEveryRoleAndThePrimaryOne() throws Exception {
        jdbc.update("""
                INSERT INTO mercato_iam.roles
                    (role_id, role_code, realm_type, scope_type, display_name, is_system, allows_reserved, version, created_at, updated_at)
                VALUES (gen_random_uuid(), 'AUDITOR', 'STAFF', 'PLATFORM', 'Auditor', FALSE, FALSE, 1, now(), now())
                """);
        String operator = newId();
        rows.create(operator, "STAFF", "ACTIVE", "OPS_ADMIN", "AUDITOR");
        String admin = newId();
        rows.create(admin, "STAFF", "ACTIVE", "AUDITOR", "SUPER_ADMIN");

        TestTokens.get(port, "/api/v1/admin/audit-logs", TestTokens.staff(operator));
        TestTokens.get(port, "/api/v1/admin/no-such-page", TestTokens.staff(admin));

        assertThat(rolesInAudit(operator)).containsExactly("AUDITOR", "[\"AUDITOR\", \"OPS_ADMIN\"]");
        assertThat(rolesInAudit(admin)).containsExactly("SUPER_ADMIN", "[\"AUDITOR\", \"SUPER_ADMIN\"]");
    }

    /** jOOQ prints its banner through this logger, which would put an ASCII drawing into structured logs. */
    @Test
    void jooqBannerIsOff() {
        assertThat(LoggerFactory.getLogger("org.jooq.Constants").isInfoEnabled()).isFalse();
    }

    private void assertQueries(int expected, int status, String path, String token) throws Exception {
        AUTHORIZATION_QUERIES.set(0);
        assertThat(TestTokens.get(port, path, token).statusCode()).as(path).isEqualTo(status);
        assertThat(AUTHORIZATION_QUERIES).as(path).hasValue(expected);
    }

    private void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
        assertThat(json(response).get("code").asString()).isEqualTo(code);
    }

    private JsonNode json(HttpResponse<String> response) {
        return objectMapper.readTree(response.body());
    }

    private List<String> rolesInAudit(String actorId) {
        return jdbc.queryForObject(
                "SELECT actor_role, metadata ->> 'actorRoles' FROM mercato_iam.audit_logs WHERE actor_id = ?",
                (row, number) -> List.of(row.getString(1), row.getString(2)), actorId);
    }

    private double forbidden() {
        return meters.get("mercato_iam_access_denied_total").tag("code", "FORBIDDEN").counter().count();
    }

    private static String newId() {
        return UUID.randomUUID().toString();
    }
}

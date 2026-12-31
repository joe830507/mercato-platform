package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/** Creating staff, resending the setup email, lifting lockouts and the bootstrap, with a real Keycloak. */
@Tag("keycloak")
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.opentelemetry.logging.export.otlp.enabled=false",
                "mercato.security.authorization-source=database",
                "mercato.iam.admin-api.enabled=true",
                "mercato.iam.sync.enabled=true",
                "mercato.iam.sync.buyer-client-secret=" + TestKeycloak.SYNC_SECRET,
                "mercato.iam.sync.staff-client-secret=" + TestKeycloak.SYNC_SECRET
        }
)
// Stops the worker with the containers; a cached context would keep polling a database that is gone.
@DirtiesContext
class StaffOnboardingIntegrationTest {

    private static final String BUYERS = "mercato-buyer";
    private static final String STAFF = "mercato-staff";
    private static final String IAM = "/api/v1/admin/iam/";
    private static final String CREATE = IAM + "staff-accounts";
    private static final String REASON = "{\"reason\": \"依工單申請處理\"}";
    private static final String PASSWORD = "test-only-password";
    private static final String PASSWORD_CREDENTIAL =
            "{\"type\": \"password\", \"value\": \"" + PASSWORD + "\"}";
    private static final String SUPER_ADMIN = "019403f0-8a1c-7b2e-9c44-000000000001";
    private static final String OPS_ADMIN = "019403f0-8a1c-7b2e-9c44-000000000002";
    private static final String BUYER = "019403f0-8a1c-7b2e-9c44-000000000003";
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @Container
    static final TestMailpit MAILPIT = new TestMailpit(NETWORK);

    @Container
    static final TestKeycloak KEYCLOAK = new TestKeycloak().withNetwork(NETWORK);

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
        registry.add("mercato.security.buyer.issuer-uri", () -> KEYCLOAK.issuer(BUYERS));
        registry.add("mercato.security.staff.issuer-uri", () -> KEYCLOAK.issuer(STAFF));
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DataSource dataSource;

    private AccountRows rows;
    private String adminId;
    private String admin;
    private String email;

    @BeforeEach
    void setUp() throws Exception {
        rows = new AccountRows(jdbc);
        email = newEmail();
        String adminEmail = newEmail();
        adminId = KEYCLOAK.createUser(STAFF, adminEmail, true, PASSWORD_CREDENTIAL);
        rows.create(adminId, "STAFF", "ACTIVE", "SUPER_ADMIN");
        admin = KEYCLOAK.accessToken(STAFF, adminEmail, PASSWORD);
    }

    @Test
    void newStaffMemberIsSavedEnabledAndInvited(CapturedOutput output) throws Exception {
        String entered = "New+" + email.toUpperCase();
        email = "new+" + email;

        HttpResponse<String> response = create(body(entered, " 測試營運員 ", OPS_ADMIN, SUPER_ADMIN));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        JsonNode account = JSON.readTree(response.body());
        String accountId = account.get("accountId").asString();
        assertThat(account.get("email").asString()).isEqualTo(email);
        assertThat(account.get("displayName").asString()).isEqualTo("測試營運員");
        assertThat(account.get("realmType").asString()).isEqualTo("STAFF");
        assertThat(account.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(account.get("version").asLong()).isEqualTo(1);
        assertThat(account.get("keycloakSync").asString()).isEqualTo("PENDING");
        assertThat(account.get("roleAssignments").valueStream().map(role -> role.get("roleCode").asString()))
                .containsExactlyInAnyOrder("OPS_ADMIN", "SUPER_ADMIN");
        assertThat(jdbc.queryForList("SELECT DISTINCT granted_by FROM mercato_iam.account_roles WHERE account_id = ?",
                String.class, accountId)).containsExactly(adminId);
        assertThat(jdbc.queryForMap("""
                SELECT actor_id, actor_role, outcome, reason, before_state, after_state::text AS after
                FROM mercato_iam.audit_logs WHERE action = 'STAFF_ACCOUNT_CREATE' AND resource_id = ?
                """, accountId))
                .containsEntry("actor_id", adminId).containsEntry("actor_role", "SUPER_ADMIN")
                .containsEntry("outcome", "SUCCESS").containsEntry("reason", "integration test")
                .containsEntry("before_state", null)
                .hasEntrySatisfying("after", after -> assertThat(JSON.readTree((String) after)).isEqualTo(JSON.readTree("""
                        {"status": "ACTIVE", "roleCode": ["OPS_ADMIN", "SUPER_ADMIN"], "scopeType": "PLATFORM",
                         "version": 1}
                        """)));

        awaitSynced(accountId);
        JsonNode user = JSON.readTree(KEYCLOAK.admin(STAFF, "GET", "/users/" + accountId, null).body());
        assertThat(user.get("enabled").asBoolean()).isTrue();
        assertThat(user.get("requiredActions").valueStream().map(JsonNode::asString))
                .containsExactlyInAnyOrder("UPDATE_PASSWORD", "CONFIGURE_TOTP");
        assertThat(JSON.readTree(KEYCLOAK.admin(STAFF, "GET", "/users/" + accountId + "/credentials", null).body()))
                .as("no temporary password").isEmpty();
        assertThat(MAILPIT.messagesTo(email)).singleElement().asString().contains("Update Password", "Configure OTP");

        assertProblem(create(body(entered, null, OPS_ADMIN)), 409, "ACCOUNT_ALREADY_EXISTS");
        assertThat(audit("STAFF_ACCOUNT_CREATE", accountId))
                .containsExactly("SUCCESS:", "DENIED:ACCOUNT_ALREADY_EXISTS");
        assertThat(output.getAll().toLowerCase()).doesNotContain(email);
    }

    /** Keycloak never gets a name, so its profile must not require one. */
    @Test
    void newStaffMemberCanSignInWithoutANameInKeycloak() throws Exception {
        String accountId = created(create(body(email, "測試營運員", OPS_ADMIN)));
        awaitSynced(accountId);
        // Stands in for the setup link; the password grant of the test client does not ask for TOTP.
        assertThat(KEYCLOAK.admin(STAFF, "PUT", "/users/" + accountId, "{\"requiredActions\": []}").statusCode())
                .isEqualTo(204);
        assertThat(KEYCLOAK.admin(STAFF, "PUT", "/users/" + accountId + "/reset-password", PASSWORD_CREDENTIAL)
                .statusCode()).isEqualTo(204);
        assertThat(userByEmail().has("firstName")).isFalse();
        assertThat(userByEmail().has("lastName")).isFalse();

        HttpResponse<String> me = TestTokens.get(
                port, "/api/v1/admin/me", KEYCLOAK.accessToken(STAFF, email, PASSWORD));

        assertThat(me.statusCode()).as(me.body()).isEqualTo(200);
        assertThat(JSON.readTree(me.body()).get("displayName").asString()).isEqualTo("測試營運員");
    }

    @Test
    void aNewUserIsDisabledUntilTheAccountIsSaved() throws Exception {
        try (Connection connection = lock("roles", "role_code", "SUPER_ADMIN")) {
            assertProblem(create(body(email, null, OPS_ADMIN)), 503, "SERVICE_UNAVAILABLE");
            connection.rollback();
        }
        JsonNode leftover = userByEmail();
        String accountId = leftover.get("id").asString();
        assertThat(leftover.get("enabled").asBoolean()).isFalse();
        assertNothingSaved(accountId);
        assertThat(audit("STAFF_ACCOUNT_CREATE", accountId)).isEmpty();

        assertThat(created(create(body(email, null, OPS_ADMIN)))).as("the leftover is used").isEqualTo(accountId);
    }

    @ParameterizedTest
    @ValueSource(strings = {"account_roles", "audit_logs", "keycloak_sync_tasks"})
    void failedTransactionSavesNothingAndCanBeRepeated(String table) throws Exception {
        // The condition keeps the trigger away from other rows, such as those of the sync worker.
        String column = table.equals("audit_logs") ? "resource_id" : "account_id";
        jdbc.execute("""
                CREATE FUNCTION mercato_iam.test_fail() RETURNS trigger LANGUAGE plpgsql
                AS $$ BEGIN RAISE EXCEPTION 'test failure'; END; $$
                """);
        jdbc.execute("CREATE TRIGGER trg_test_fail BEFORE INSERT ON mercato_iam." + table + " FOR EACH ROW WHEN (NEW."
                + column + " <> '" + adminId + "') EXECUTE FUNCTION mercato_iam.test_fail()");
        try {
            assertProblem(create(body(email, null, OPS_ADMIN)), 500, "INTERNAL_ERROR");
        } finally {
            jdbc.execute("DROP FUNCTION mercato_iam.test_fail() CASCADE");
        }
        String accountId = userByEmail().get("id").asString();
        assertNothingSaved(accountId);

        assertThat(created(create(body(email, null, OPS_ADMIN)))).isEqualTo(accountId);
        assertThat(audit("STAFF_ACCOUNT_CREATE", accountId)).containsExactly("SUCCESS:");
    }

    @ParameterizedTest
    @CsvSource({"true, false", "false, true", "true, true"})
    void anyOtherExistingUserIsLeftAlone(boolean enabled, boolean password) throws Exception {
        String userId = KEYCLOAK.createUser(STAFF, email, enabled, password ? PASSWORD_CREDENTIAL : "");

        assertProblem(create(body(email, null, OPS_ADMIN)), 409, "ACCOUNT_ALREADY_EXISTS");

        assertNothingSaved(userId);
        assertThat(audit("STAFF_ACCOUNT_CREATE", userId)).containsExactly("DENIED:ACCOUNT_ALREADY_EXISTS");
        assertThat(userByEmail().get("enabled").asBoolean()).isEqualTo(enabled);
    }

    @Test
    void aDisabledAccountIsNotRecreated() throws Exception {
        String userId = KEYCLOAK.createUser(STAFF, email, false, "");
        rows.create(userId, "STAFF", "DISABLED");

        assertProblem(create(body(email, null, SUPER_ADMIN)), 409, "ACCOUNT_ALREADY_EXISTS");

        assertThat(rows.roles(userId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT status FROM mercato_iam.accounts WHERE account_id = ?", String.class, userId))
                .isEqualTo("DISABLED");
    }

    @Test
    void theSameEmailAtTheSameTimeCreatesOneAccount() throws Exception {
        List<HttpResponse<String>> responses = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<HttpResponse<String>>> requests = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                requests.add(executor.submit(() -> create(body(email, null, OPS_ADMIN))));
            }
            for (Future<HttpResponse<String>> request : requests) {
                responses.add(request.get());
            }
        }

        assertThat(responses.stream().map(HttpResponse::statusCode)).containsExactlyInAnyOrder(201, 409, 409, 409);
        String accountId = userByEmail().get("id").asString();
        assertThat(rows.accounts(accountId)).isEqualTo(1);
        assertThat(rows.roles(accountId)).isEqualTo(1);
        assertThat(audit("STAFF_ACCOUNT_CREATE", accountId)).containsExactlyInAnyOrder("SUCCESS:",
                "DENIED:ACCOUNT_ALREADY_EXISTS", "DENIED:ACCOUNT_ALREADY_EXISTS", "DENIED:ACCOUNT_ALREADY_EXISTS");
        awaitSynced(accountId);
        assertThat(MAILPIT.messagesTo(email)).hasSize(1);
    }

    @Test
    void keycloakOutageSavesNothingAndHoldsNoTransaction() throws Exception {
        KEYCLOAK.getDockerClient().pauseContainerCmd(KEYCLOAK.getContainerId()).exec();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<HttpResponse<String>> request = executor.submit(() -> create(body(email, null, OPS_ADMIN)));
            await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(3)).until(() -> jdbc.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity
                    WHERE state LIKE 'idle in transaction%' AND datname = current_database()
                    """, Integer.class) == 0);
            assertThat(request.isDone()).as("still waiting for Keycloak").isFalse();
            assertProblem(request.get(), 503, "SERVICE_UNAVAILABLE");
        } finally {
            KEYCLOAK.getDockerClient().unpauseContainerCmd(KEYCLOAK.getContainerId()).exec();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mercato_iam.accounts WHERE email = ?",
                Integer.class, email)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM mercato_iam.audit_logs WHERE action = 'STAFF_ACCOUNT_CREATE' AND actor_id = ?
                """, Integer.class, adminId)).isZero();

        created(create(body(email, null, OPS_ADMIN)));
    }

    @ParameterizedTest
    @CsvSource({"DISABLE, ACCOUNT_NOT_ACTIVE", "REVOKE, FORBIDDEN"})
    void anAdminWhoLosesAccessWhileWaitingCreatesNobody(String change, String code) throws Exception {
        HttpResponse<String> response;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
                Connection connection = lock("roles", "role_code", "SUPER_ADMIN");
                Statement statement = connection.createStatement()) {
            Future<HttpResponse<String>> request = executor.submit(() -> create(body(email, null, SUPER_ADMIN)));
            awaitWaitingForLock(1);
            statement.execute((change.equals("DISABLE")
                    ? "UPDATE mercato_iam.accounts SET status = 'DISABLED'" : "DELETE FROM mercato_iam.account_roles")
                    + " WHERE account_id = '" + adminId + "'");
            connection.commit();
            response = request.get();
        }

        assertProblem(response, 403, code);
        String userId = userByEmail().get("id").asString();
        assertNothingSaved(userId);
        assertThat(audit("STAFF_ACCOUNT_CREATE", userId)).containsExactly("DENIED:" + code);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"roles": [%1$s], "reason": "integration test"}                                         | email               | REQUIRED
            {"email": "no-at-sign", "roles": [%1$s], "reason": "integration test"}                  | email               | INVALID_FORMAT
            {"email": "a@b@example.com", "roles": [%1$s], "reason": "integration test"}             | email               | INVALID_FORMAT
            {"email": "a..b@example.com", "roles": [%1$s], "reason": "integration test"}            | email               | INVALID_FORMAT
            {"email": "a@example.com", "reason": "integration test"}                                | roles               | REQUIRED
            {"email": "a@example.com", "roles": [], "reason": "integration test"}                   | roles               | REQUIRED
            {"email": "a@example.com", "roles": [null], "reason": "integration test"}               | roles[0].roleId     | REQUIRED
            {"email": "a@example.com", "roles": [%1$s, %1$s], "reason": "integration test"}         | roles[1].roleId     | INVALID_VALUE
            {"email": "a@example.com", "roles": [%1$s, %2$s], "reason": "integration test"}         | roles[1].roleId     | INVALID_VALUE
            {"email": "a@example.com", "roles": [%3$s], "reason": "integration test"}               | roles[0].scopeType  | INVALID_VALUE
            {"email": "a@example.com", "roles": [%4$s], "reason": "integration test"}               | roles[0].scopeId    | INVALID_VALUE
            {"email": "a@example.com", "displayName": "a\\u0000b", "roles": [%1$s], "reason": "integration test"} | displayName | INVALID_FORMAT
            {"email": "a@example.com", "roles": [%1$s], "reason": "abcd"}                           | reason              | TOO_SHORT
            {"email": "a@example.com", "roles": [%1$s]}                                             | reason              | REQUIRED
            """)
    void invalidInputIsRejectedBeforeAnythingIsCreated(String body, String field, String code) throws Exception {
        HttpResponse<String> response = create(body.formatted(role(OPS_ADMIN), role(BUYER),
                "{\"roleId\": \"" + OPS_ADMIN + "\", \"scopeType\": \"SELLER\", \"scopeId\": \"s\"}",
                "{\"roleId\": \"" + OPS_ADMIN + "\", \"scopeType\": \"PLATFORM\", \"scopeId\": \"s\"}"));

        assertProblem(response, 400, "INVALID_REQUEST");
        JsonNode error = JSON.readTree(response.body()).get("details").get("errors").get(0);
        assertThat(error.get("field").asString()).isEqualTo(field);
        assertThat(error.get("code").asString()).isEqualTo(code);
        assertThat(JSON.readTree(KEYCLOAK.admin(STAFF, "GET", "/users?exact=true&email=a@example.com", null).body()))
                .isEmpty();
    }

    @Test
    void unknownRoleAndOverlongValuesAreRejected() throws Exception {
        assertProblem(create(body(email, null, UUID.randomUUID().toString())), 400, "INVALID_REQUEST");
        assertProblem(create(body(email, null, "not-a-uuid")), 400, "INVALID_REQUEST");
        assertProblem(create(body(email, "x".repeat(129), OPS_ADMIN)), 400, "INVALID_REQUEST");
        assertProblem(create(body("x".repeat(257 - email.length()) + email, null, OPS_ADMIN)), 400, "INVALID_REQUEST");
        assertThat(JSON.readTree(KEYCLOAK.admin(STAFF, "GET", "/users?exact=true&email=" + email, null).body()))
                .isEmpty();
    }

    @Test
    void onlySuperAdminsMayUseTheseOperations() throws Exception {
        String operatorId = KEYCLOAK.createUser(STAFF, email, true, PASSWORD_CREDENTIAL);
        rows.create(operatorId, "STAFF", "ACTIVE", "OPS_ADMIN");
        String operator = KEYCLOAK.accessToken(STAFF, email, PASSWORD);
        String buyerEmail = newEmail();
        String buyerId = KEYCLOAK.createUser(BUYERS, buyerEmail, true, PASSWORD_CREDENTIAL);
        rows.create(buyerId, "BUYER", "ACTIVE", "BUYER");
        String buyer = KEYCLOAK.accessToken(BUYERS, buyerEmail, PASSWORD);

        String target = newEmail();
        for (var request : Map.of(
                CREATE, body(target, null, OPS_ADMIN),
                path(operatorId, "setup-email"), REASON,
                path(operatorId, "unlock"), REASON).entrySet()) {
            assertProblem(TestTokens.post(port, request.getKey(), operator, request.getValue()), 403, "FORBIDDEN");
            assertProblem(TestTokens.post(port, request.getKey(), buyer, request.getValue()), 403, "FORBIDDEN");
            assertProblem(TestTokens.post(port, request.getKey(), null, request.getValue()), 401, "UNAUTHENTICATED");
        }
        assertThat(tasks(operatorId)).isZero();
        assertThat(rows.audits("HTTP_ACCESS_DENIED", operatorId)).isEqualTo(3);
        assertThat(JSON.readTree(KEYCLOAK.admin(STAFF, "GET", "/users?exact=true&email=" + target, null).body()))
                .isEmpty();
    }

    @Test
    void setupEmailIsSentAgainUntilTheSetupIsComplete() throws Exception {
        String accountId = created(create(body(email, null, OPS_ADMIN)));
        awaitSynced(accountId);

        HttpResponse<String> response = post(accountId, "setup-email");

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(response.body()).isEmpty();
        awaitSynced(accountId);
        assertThat(MAILPIT.messagesTo(email)).hasSize(2);
        assertThat(audit("SETUP_EMAIL_RESEND", accountId)).containsExactly("SUCCESS:");
        assertThat(jdbc.queryForObject("SELECT version FROM mercato_iam.accounts WHERE account_id = ?",
                Long.class, accountId)).isEqualTo(1);

        String completeEmail = newEmail();
        String completeId = KEYCLOAK.createUser(STAFF, completeEmail, true, PASSWORD_CREDENTIAL + """
                , {"type": "otp", "secretData": "{\\"value\\":\\"test-only-otp-seed\\"}",
                 "credentialData": "{\\"subType\\":\\"totp\\",\\"digits\\":6,\\"period\\":30,\\"algorithm\\":\\"HmacSHA1\\"}"}
                """);
        rows.create(completeId, "STAFF", "ACTIVE", "OPS_ADMIN");
        assertThat(post(completeId, "setup-email").statusCode()).isEqualTo(202);
        awaitSynced(completeId);
        assertThat(MAILPIT.messagesTo(completeEmail)).isEmpty();
    }

    @Test
    void theSetupLinkEndsOnAPageThatLeadsBackToTheAdminFrontend() throws Exception {
        awaitSynced(created(create(body(email, null, OPS_ADMIN))));
        Matcher link = Pattern.compile("http\\S+action-token\\S+").matcher(MAILPIT.messagesTo(email).getFirst());
        assertThat(link.find()).isTrue();
        String key = link.group().replaceFirst(".*[?&]key=([^&]+).*", "$1");
        JsonNode claims = TestKeycloak.claims(key);
        assertThat(claims.get("exp").asLong() - claims.get("iat").asLong()).as("lifespan of the link").isEqualTo(3600);

        TestBrowser browser = new TestBrowser().open(link.group()).click("action-token");
        String secret = browser.hidden("totpSecret");
        browser.submit("totp", TestBrowser.totp(secret), "userLabel", "test");
        browser.submit("password-new", PASSWORD, "password-confirm", PASSWORD);

        assertThat(browser.hasLinkTo("http://localhost:5173/")).as(browser.toString()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {BUYERS, STAFF})
    void unlockLetsTheUserSignInAgain(String realm) throws Exception {
        String accountId = KEYCLOAK.createUser(realm, email, true, PASSWORD_CREDENTIAL);
        rows.create(accountId, realm.equals(STAFF) ? "STAFF" : "BUYER", "ACTIVE");
        for (int i = 0; i < 5; i++) {
            KEYCLOAK.login(realm, email, "wrong", "openid");
        }
        await().atMost(Duration.ofSeconds(30))
                .until(() -> KEYCLOAK.login(realm, email, PASSWORD, "openid").statusCode() != 200);

        assertThat(post(accountId, "unlock").statusCode()).isEqualTo(202);

        awaitSynced(accountId);
        assertThat(KEYCLOAK.login(realm, email, PASSWORD, "openid").statusCode()).isEqualTo(200);
        assertThat(audit("ACCOUNT_UNLOCK", accountId)).containsExactly("SUCCESS:");
    }

    @ParameterizedTest
    @CsvSource({
            "BUYER, ACTIVE,      setup-email, SETUP_EMAIL_RESEND",
            "STAFF, DISABLED,    setup-email, SETUP_EMAIL_RESEND",
            "STAFF, DISABLED,    unlock,      ACCOUNT_UNLOCK",
            "BUYER, SUSPENDED,   unlock,      ACCOUNT_UNLOCK",
            "BUYER, DEACTIVATED, unlock,      ACCOUNT_UNLOCK"
    })
    void operationsThatDoNotApplyAreRejectedAndAudited(String realm, String status, String operation, String action)
            throws Exception {
        String accountId = UUID.randomUUID().toString();
        assertProblem(post(accountId, operation), 404, "NOT_FOUND");
        rows.create(accountId, realm, status);

        assertProblem(post(accountId, operation), 409, "INVALID_STATUS_TRANSITION");
        assertProblem(TestTokens.post(port, path(accountId, operation), admin, "{\"reason\": \"abcd\"}"),
                400, "INVALID_REQUEST");

        assertThat(tasks(accountId)).isZero();
        assertThat(audit(action, accountId)).containsExactly("DENIED:NOT_FOUND", "DENIED:INVALID_STATUS_TRANSITION");
    }

    @ParameterizedTest
    @CsvSource({"setup-email, SETUP_EMAIL_RESEND", "unlock, ACCOUNT_UNLOCK"})
    void requestsGiveUpOnALockedAccountButIgnoreStaffChanges(String operation, String action) throws Exception {
        String accountId = KEYCLOAK.createUser(STAFF, email, true, "");
        rows.create(accountId, "STAFF", "ACTIVE", "OPS_ADMIN");

        try (Connection connection = lock("accounts", "account_id", accountId)) {
            assertProblem(post(accountId, operation), 503, "SERVICE_UNAVAILABLE");
            connection.rollback();
        }
        assertThat(tasks(accountId)).isZero();
        assertThat(audit(action, accountId)).isEmpty();

        try (Connection connection = lock("roles", "role_code", "SUPER_ADMIN")) {
            assertThat(post(accountId, operation).statusCode()).isEqualTo(202);
            connection.rollback();
        }
        assertThat(audit(action, accountId)).containsExactly("SUCCESS:");
    }

    /**
     * Without a task row, inserting one waits for the account through its foreign key. Whoever saved the task before
     * locking the account would deadlock with the other change.
     */
    @ParameterizedTest
    @CsvSource({"setup-email, true", "setup-email, false", "unlock, true", "unlock, false"})
    void requestAndDisableAtTheSameTimeNeverDeadlock(String operation, boolean disableFirst) throws Exception {
        String accountId = KEYCLOAK.createUser(STAFF, email, true, "");
        rows.create(accountId, "STAFF", "ACTIVE", "OPS_ADMIN");
        Callable<HttpResponse<String>> disable = () -> post(accountId, "disable");
        Callable<HttpResponse<String>> request = () -> post(accountId, operation);

        Future<HttpResponse<String>> first;
        Future<HttpResponse<String>> second;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
                Connection connection = lock("accounts", "account_id", accountId)) {
            first = executor.submit(disableFirst ? disable : request);
            awaitWaitingForLock(1);
            second = executor.submit(disableFirst ? request : disable);
            awaitWaitingForLock(2);
            connection.rollback();
        }

        assertThat(List.of(first.get().statusCode(), second.get().statusCode()))
                .isEqualTo(disableFirst ? List.of(200, 409) : List.of(202, 200));
        awaitSynced(accountId);
        assertThat(userByEmail().get("enabled").asBoolean()).isFalse();
    }

    @Test
    void bootstrapCreatesTheFirstSuperAdminOnce(CapturedOutput output) throws Exception {
        nobodyIsSuperAdmin();

        bootstrap(" " + email.toUpperCase() + " ").close();

        String accountId = userByEmail().get("id").asString();
        assertThat(superAdmins()).containsExactly(accountId);
        assertThat(jdbc.queryForMap("""
                SELECT actor_id, actor_role, actor_realm, outcome, reason
                FROM mercato_iam.audit_logs WHERE action = 'STAFF_ACCOUNT_CREATE' AND resource_id = ?
                """, accountId)).isEqualTo(Map.of("actor_id", "SYSTEM", "actor_role", "SYSTEM", "actor_realm", "SYSTEM",
                "outcome", "SUCCESS", "reason", "Bootstrap of the first SUPER_ADMIN"));
        awaitSynced(accountId);
        assertThat(userByEmail().get("enabled").asBoolean()).isTrue();
        assertThat(MAILPIT.messagesTo(email)).as("sent by the running application").hasSize(1);

        String other = newEmail();
        for (String repeated : List.of(email, other, "")) {
            bootstrap(repeated).close();
        }
        assertThat(superAdmins()).containsExactly(accountId);
        assertThat(audit("STAFF_ACCOUNT_CREATE", accountId)).containsExactly("SUCCESS:");
        assertThat(JSON.readTree(KEYCLOAK.admin(STAFF, "GET", "/users?exact=true&email=" + other, null).body()))
                .as("Keycloak is not asked").isEmpty();
        assertThat(output.getAll().toLowerCase()).doesNotContain(email);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bootstrapsAtTheSameTimeCreateOneSuperAdmin(boolean sameEmail) throws Exception {
        // While a SUPER_ADMIN exists, starting only prepares the runners.
        try (ConfigurableApplicationContext one = bootstrap(email);
                ConfigurableApplicationContext two = bootstrap(sameEmail ? email : newEmail())) {
            nobodyIsSuperAdmin();
            List<Future<Void>> runs = new ArrayList<>();
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
                    Connection connection = lock("roles", "role_code", "SUPER_ADMIN")) {
                for (ConfigurableApplicationContext context : List.of(one, two)) {
                    runs.add(executor.submit(() -> {
                        context.getBean("bootstrapRunner", ApplicationRunner.class).run(null);
                        return null;
                    }));
                }
                awaitWaitingForLock(2);
                connection.rollback();
            }
            for (Future<Void> run : runs) {
                run.get();
            }
        }
        assertThat(superAdmins()).hasSize(1);
        assertThat(audit("STAFF_ACCOUNT_CREATE", superAdmins().getFirst())).containsExactly("SUCCESS:");
    }

    @Test
    void bootstrapUsesALeftoverUserButNoOther() throws Exception {
        nobodyIsSuperAdmin();
        KEYCLOAK.createUser(STAFF, email, true, "");
        assertThatThrownBy(() -> bootstrap(email)).hasStackTraceContaining("already belongs to a staff user")
                .satisfies(failure -> assertThat(failure.toString()).doesNotContain(email));
        assertThatThrownBy(() -> bootstrap("")).hasStackTraceContaining("mercato.iam.bootstrap.email is required");
        assertThatThrownBy(() -> bootstrap("not-an-email")).hasStackTraceContaining("does not accept this email");
        assertThat(superAdmins()).isEmpty();

        email = newEmail();
        String leftover = KEYCLOAK.createUser(STAFF, email, false, "");
        bootstrap(email).close();
        assertThat(superAdmins()).containsExactly(leftover);
    }

    @Test
    void bootstrapFailsWithoutKeycloakAndSavesNothing() throws Exception {
        nobodyIsSuperAdmin();
        assertThatThrownBy(() -> bootstrap(email, "--mercato.iam.sync.staff-client-secret=wrong"))
                .hasStackTraceContaining("HTTP_401 token");
        assertThat(superAdmins()).isEmpty();
    }

    /** Starts the application the way the documented command does. */
    private static ConfigurableApplicationContext bootstrap(String email, String... more) {
        List<String> arguments = new ArrayList<>(List.of(
                "--mercato.iam.bootstrap.enabled=true",
                "--mercato.iam.bootstrap.email=" + email,
                "--mercato.iam.sync.staff-client-secret=" + TestKeycloak.SYNC_SECRET,
                "--mercato.security.staff.issuer-uri=" + KEYCLOAK.issuer(STAFF),
                "--mercato.outbox.relay-scheduling-enabled=false",
                "--management.otlp.metrics.export.enabled=false",
                "--management.tracing.export.otlp.enabled=false",
                "--management.opentelemetry.logging.export.otlp.enabled=false"));
        MercatoContainers.registerProperties(
                (name, value) -> arguments.add("--" + name + "=" + value.get()), POSTGRES, REDIS);
        arguments.addAll(List.of(more));
        ConfigurableApplicationContext context = new SpringApplicationBuilder(MercatoApplication.class)
                .web(WebApplicationType.NONE).run(arguments.toArray(String[]::new));
        assertThat(MercatoApplication.ranOneOffCommand(context)).isTrue();
        return context;
    }

    private void nobodyIsSuperAdmin() {
        jdbc.update("DELETE FROM mercato_iam.account_roles");
    }

    private List<String> superAdmins() {
        return jdbc.queryForList("SELECT account_id FROM mercato_iam.account_roles WHERE role_id = ?::uuid",
                String.class, SUPER_ADMIN);
    }

    private HttpResponse<String> create(String body) throws Exception {
        return TestTokens.post(port, CREATE, admin, body);
    }

    private HttpResponse<String> post(String accountId, String operation) throws Exception {
        return TestTokens.post(port, path(accountId, operation), admin, REASON);
    }

    private static String path(String accountId, String operation) {
        return IAM + "accounts/" + accountId + "/" + operation;
    }

    private static String body(String email, String displayName, String... roleIds) {
        List<Map<String, String>> roles = new ArrayList<>();
        for (String roleId : roleIds) {
            roles.add(Map.of("roleId", roleId, "scopeType", "PLATFORM"));
        }
        var body = JSON.createObjectNode().put("email", email).put("displayName", displayName)
                .put("reason", "integration test");
        body.set("roles", JSON.valueToTree(roles));
        return JSON.writeValueAsString(body);
    }

    private static String role(String roleId) {
        return "{\"roleId\": \"" + roleId + "\", \"scopeType\": \"PLATFORM\", \"scopeId\": null}";
    }

    private static String created(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return JSON.readTree(response.body()).get("accountId").asString();
    }

    private static void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(JSON.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }

    private static String newEmail() {
        return UUID.randomUUID() + "@example.com";
    }

    private JsonNode userByEmail() throws Exception {
        JsonNode users = JSON.readTree(
                KEYCLOAK.admin(STAFF, "GET", "/users?exact=true&email=" + email, null).body());
        assertThat(users).hasSize(1);
        return users.get(0);
    }

    private void assertNothingSaved(String accountId) {
        assertThat(rows.accounts(accountId)).isZero();
        assertThat(rows.roles(accountId)).isZero();
        assertThat(tasks(accountId)).isZero();
    }

    /** Each entry as {@code outcome:errorCode}. */
    private List<String> audit(String action, String accountId) {
        return jdbc.queryForList("""
                SELECT outcome || ':' || COALESCE(metadata ->> 'errorCode', '') FROM mercato_iam.audit_logs
                WHERE action = ? AND resource_type = 'account' AND resource_id = ? ORDER BY created_at
                """, String.class, action, accountId);
    }

    private int tasks(String accountId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM mercato_iam.keycloak_sync_tasks WHERE account_id = ?", Integer.class, accountId);
    }

    private void awaitSynced(String accountId) {
        await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.queryForObject("""
                SELECT requested_version = synced_version FROM mercato_iam.keycloak_sync_tasks WHERE account_id = ?
                """, Boolean.class, accountId));
    }

    /** The caller releases the row by ending the transaction. */
    private Connection lock(String table, String column, String key) throws SQLException {
        Connection connection = dataSource.getConnection();
        connection.setAutoCommit(false);
        try (Statement statement = connection.createStatement()) {
            statement.execute("SELECT 1 FROM mercato_iam." + table + " WHERE " + column + " = '" + key + "' FOR UPDATE");
        }
        return connection;
    }

    private void awaitWaitingForLock(int transactions) {
        await().pollInterval(Duration.ofMillis(20)).atMost(Duration.ofSeconds(10)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'", Integer.class) == transactions);
    }
}

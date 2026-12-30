package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs the sync worker and "sign out on all devices" against a real Keycloak and mail server. Most
 * status changes are written with the SQL of the database design, to control their timing; one test goes through the
 * admin API.
 */
@Testcontainers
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
class KeycloakSyncIntegrationTest {

    private static final String BUYERS = "mercato-buyer";
    private static final String STAFF = "mercato-staff";
    private static final String PASSWORD = "test-only-password";
    private static final Duration PATIENCE = Duration.ofSeconds(30);
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final Network NETWORK = Network.newNetwork();

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @Container
    @SuppressWarnings("resource")
    static final GenericContainer<?> MAILPIT =
            new GenericContainer<>(DockerImageName.parse("axllent/mailpit:v1.33.1"))
                    .withNetwork(NETWORK).withNetworkAliases("mailpit").withExposedPorts(8025);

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
    private PlatformTransactionManager transactionManager;

    @Autowired
    private DataSource dataSource;

    private String email;

    @BeforeEach
    void newEmail() {
        email = UUID.randomUUID() + "@example.invalid";
    }

    @Test
    void buyerSignsOutOnAllDevices() throws Exception {
        String buyerId = createUser(BUYERS, true, PASSWORD);
        JsonNode phone = login(BUYERS, "openid");
        JsonNode laptop = login(BUYERS, "openid");
        JsonNode offline = login(BUYERS, "openid offline_access");
        // Keycloak compares whole seconds when it rejects offline tokens issued before the logout.
        Thread.sleep(1_100);

        HttpResponse<String> response = revokeAll("/api/v1/me", phone);

        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        assertThat(response.body()).isEmpty();
        assertThat(response.headers().firstValue("X-Correlation-Id")).isPresent();
        awaitSynced(buyerId);
        for (JsonNode device : List.of(phone, laptop, offline)) {
            assertThat(refresh(BUYERS, device)).isEqualTo(400);
        }
        assertThat(TestTokens.get(port, "/api/v1/me", accessToken(laptop)).statusCode())
                .as("access tokens stay valid until they expire (D6)").isEqualTo(200);
        assertThat(jdbc.queryForMap("""
                SELECT actor_id, actor_role, actor_realm, resource_type, resource_id, outcome
                FROM mercato_iam.audit_logs WHERE action = 'SESSIONS_REVOKE_ALL' AND actor_id = ?
                """, buyerId)).containsValues(buyerId, "BUYER", BUYERS, "account", "SUCCESS");

        JsonNode again = login(BUYERS, "openid");
        assertThat(refresh(BUYERS, again)).as("a new login is not affected").isEqualTo(200);
    }

    @Test
    void staffSignOutOnAllDevicesAndRealmsStayApart() throws Exception {
        String staffId = createUser(STAFF, true, PASSWORD);
        createAccount(staffId, "STAFF");
        JsonNode session = login(STAFF, "openid");
        assertThat(revokeAll("/api/v1/me", session).statusCode()).isEqualTo(403);
        assertThat(refresh(STAFF, session)).isEqualTo(200);

        assertThat(revokeAll("/api/v1/admin/me", session).statusCode()).isEqualTo(202);

        awaitSynced(staffId);
        assertThat(refresh(STAFF, session)).isEqualTo(400);

        createUser(BUYERS, true, PASSWORD);
        assertThat(revokeAll("/api/v1/admin/me", login(BUYERS, "openid")).statusCode()).isEqualTo(403);
        assertThat(HTTP.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/v1/me/sessions/revoke-all"))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString()).statusCode())
                .isEqualTo(401);
    }

    @Test
    void suspendedBuyerIsLockedOutAndOldSessionsStayDeadAfterwards() throws Exception {
        String buyerId = createUser(BUYERS, true, PASSWORD);
        JsonNode session = login(BUYERS, "openid");
        assertThat(TestTokens.get(port, "/api/v1/me", accessToken(session)).statusCode()).isEqualTo(200);
        JsonNode before = user(BUYERS, buyerId);

        changeStatus(buyerId, "SUSPENDED");
        assertThat(TestTokens.get(port, "/api/v1/me", accessToken(session)).body()).contains("ACCOUNT_NOT_ACTIVE");
        assertThat(revokeAll("/api/v1/me", session).statusCode()).isEqualTo(403);
        awaitSynced(buyerId);
        assertThat(user(BUYERS, buyerId).get("enabled").asBoolean()).isFalse();
        assertThat(KEYCLOAK.login(BUYERS, email, PASSWORD, "openid").statusCode()).isEqualTo(400);

        changeStatus(buyerId, "ACTIVE");
        awaitSynced(buyerId);
        assertThat(refresh(BUYERS, session)).isEqualTo(400);
        assertThat(refresh(BUYERS, login(BUYERS, "openid"))).isEqualTo(200);
        JsonNode after = user(BUYERS, buyerId);
        for (String property : List.of(
                "email", "username", "firstName", "lastName", "emailVerified", "requiredActions", "enabled")) {
            assertThat(after.get(property)).as(property).isEqualTo(before.get(property));
        }
    }

    @ParameterizedTest
    @CsvSource({
            "mercato-buyer, BUYER, /api/v1/me, suspend, unsuspend",
            "mercato-staff, STAFF, /api/v1/admin/me, disable, enable"
    })
    void adminApiChangesReachKeycloakAndTheAccountBecomesSynced(
            String realm, String realmType, String me, String block, String unblock
    ) throws Exception {
        String adminId = createUser(STAFF, true, PASSWORD);
        new AccountRows(jdbc).create(adminId, "STAFF", "ACTIVE", "SUPER_ADMIN");
        String admin = accessToken(login(STAFF, "openid"));
        email = UUID.randomUUID() + "@example.invalid";
        String targetId = createUser(realm, true, PASSWORD);
        createAccount(targetId, realmType);
        JsonNode session = login(realm, "openid");
        assertThat(accountDetail(admin, targetId).get("keycloakSync").asString()).isEqualTo("SYNCED");

        assertThat(changeThroughApi(admin, targetId, block)).isEqualTo("PENDING");

        assertThat(TestTokens.get(port, me, accessToken(session)).body()).contains("ACCOUNT_NOT_ACTIVE");
        awaitSyncedInApi(admin, targetId);
        assertThat(user(realm, targetId).get("enabled").asBoolean()).isFalse();
        assertThat(refresh(realm, session)).isEqualTo(400);
        assertThat(KEYCLOAK.login(realm, email, PASSWORD, "openid").statusCode()).isEqualTo(400);

        assertThat(changeThroughApi(admin, targetId, unblock)).isEqualTo("PENDING");

        awaitSyncedInApi(admin, targetId);
        assertThat(user(realm, targetId).get("enabled").asBoolean()).isTrue();
        assertThat(refresh(realm, session)).as("the old session stays dead").isEqualTo(400);
        assertThat(TestTokens.get(port, me, accessToken(login(realm, "openid"))).statusCode()).isEqualTo(200);
    }

    /**
     * Without a task row, inserting one waits for the account through its foreign key. Whoever saved the task before
     * locking the account would deadlock with the suspension.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void suspensionAndSignOutAtTheSameTimeBothSucceed(boolean suspensionFirst) throws Exception {
        String adminId = createUser(STAFF, true, PASSWORD);
        new AccountRows(jdbc).create(adminId, "STAFF", "ACTIVE", "SUPER_ADMIN");
        String admin = accessToken(login(STAFF, "openid"));
        email = UUID.randomUUID() + "@example.invalid";
        String buyerId = createUser(BUYERS, true, PASSWORD);
        createAccount(buyerId, "BUYER");
        JsonNode session = login(BUYERS, "openid");
        Callable<Integer> suspend = () -> {
            changeThroughApi(admin, buyerId, "suspend");
            return 200;
        };
        Callable<Integer> signOut = () -> revokeAll("/api/v1/me", session).statusCode();

        Future<Integer> first;
        Future<Integer> second;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            try (Connection connection = lock("accounts", "account_id", buyerId)) {
                first = executor.submit(suspensionFirst ? suspend : signOut);
                awaitWaitingForLock(1);
                second = executor.submit(suspensionFirst ? signOut : suspend);
                awaitWaitingForLock(2);
                connection.rollback();
            }
        }

        assertThat(List.of(first.get(), second.get())).containsExactlyInAnyOrder(200, 202);
        awaitSynced(buyerId);
        assertThat(jdbc.queryForObject("SELECT status FROM mercato_iam.accounts WHERE account_id = ?",
                String.class, buyerId)).isEqualTo("SUSPENDED");
        assertThat(user(BUYERS, buyerId).get("enabled").asBoolean()).isFalse();
        assertThat(refresh(BUYERS, session)).isEqualTo(400);
    }

    @Test
    void signOutGivesUpOnALockedAccountButIgnoresStaffChanges() throws Exception {
        String staffId = createUser(STAFF, true, PASSWORD);
        createAccount(staffId, "STAFF");
        JsonNode session = login(STAFF, "openid");
        AccountRows rows = new AccountRows(jdbc);

        try (Connection connection = lock("accounts", "account_id", staffId)) {
            HttpResponse<String> response = revokeAll("/api/v1/admin/me", session);
            connection.rollback();
            assertThat(response.statusCode()).isEqualTo(503);
            assertThat(response.body()).contains("SERVICE_UNAVAILABLE");
        }
        assertThat(rows.audits("SESSIONS_REVOKE_ALL", staffId)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mercato_iam.keycloak_sync_tasks WHERE account_id = ?",
                Integer.class, staffId)).isZero();

        try (Connection connection = lock("roles", "role_code", "SUPER_ADMIN")) {
            assertThat(revokeAll("/api/v1/admin/me", session).statusCode()).isEqualTo(202);
            connection.rollback();
        }
        assertThat(rows.audits("SESSIONS_REVOKE_ALL", staffId)).isEqualTo(1);
    }

    @Test
    void suspensionThatIsLiftedAtOnceStillEndsTheSessions() throws Exception {
        String buyerId = createUser(BUYERS, true, PASSWORD);
        createAccount(buyerId, "BUYER");
        JsonNode session = login(BUYERS, "openid");

        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            changeStatus(buyerId, "SUSPENDED");
            changeStatus(buyerId, "ACTIVE");
        });

        awaitSynced(buyerId);
        assertThat(refresh(BUYERS, session)).isEqualTo(400);
        assertThat(user(BUYERS, buyerId).get("enabled").asBoolean()).isTrue();
    }

    @Test
    void rapidStatusChangesEndInTheSameStateOnBothSides() throws Exception {
        String buyerId = createUser(BUYERS, true, PASSWORD);
        createAccount(buyerId, "BUYER");

        for (String last : List.of("SUSPENDED", "ACTIVE")) {
            for (int i = 0; i < 50; i++) {
                changeStatus(buyerId, i % 2 == 0 ? "SUSPENDED" : "ACTIVE");
                Thread.sleep(ThreadLocalRandom.current().nextInt(40));
            }
            changeStatus(buyerId, last);
            awaitSynced(buyerId);
            assertThat(user(BUYERS, buyerId).get("enabled").asBoolean()).isEqualTo("ACTIVE".equals(last));
        }
    }

    @Test
    void takesOverTheTaskOfACrashedWorkerOnceItsLeaseExpires() throws Exception {
        String buyerId = createUser(BUYERS, true, PASSWORD);
        createAccount(buyerId, "BUYER");
        JsonNode session = login(BUYERS, "openid");
        jdbc.update("""
                INSERT INTO mercato_iam.keycloak_sync_tasks
                    (account_id, requested_version, synced_version, logout_requested, unlock_requested,
                     setup_email_requested, attempt_count, next_attempt_at, pending_since, lease_owner, lease_until,
                     updated_at)
                VALUES (?, 1, 0, TRUE, FALSE, FALSE, 0, now(), now(), 'crashed', now() + interval '5 seconds', now())
                """, buyerId);

        await().during(Duration.ofSeconds(2)).atMost(Duration.ofSeconds(4))
                .until(() -> refresh(BUYERS, session) == 200);
        assertThat(isSynced(buyerId)).isFalse();

        awaitSynced(buyerId);
        assertThat(refresh(BUYERS, session)).isEqualTo(400);
    }

    @Test
    void bruteForceLockoutIsLiftedOnlyOnRequest() throws Exception {
        String buyerId = createUser(BUYERS, true, PASSWORD);
        createAccount(buyerId, "BUYER");
        for (int i = 0; i < 5; i++) {
            KEYCLOAK.login(BUYERS, email, "wrong", "openid");
        }
        await().atMost(PATIENCE).until(() -> KEYCLOAK.login(BUYERS, email, PASSWORD, "openid").statusCode() != 200);

        request(buyerId, "logout_requested");
        awaitSynced(buyerId);
        assertThat(KEYCLOAK.login(BUYERS, email, PASSWORD, "openid").statusCode()).isNotEqualTo(200);

        request(buyerId, "unlock_requested");
        awaitSynced(buyerId);
        assertThat(KEYCLOAK.login(BUYERS, email, PASSWORD, "openid").statusCode()).isEqualTo(200);
    }

    @Test
    void newStaffMemberIsEnabledAndReceivesTheSetupEmail() throws Exception {
        String staffId = createUser(STAFF, false, null);
        createAccount(staffId, "STAFF");

        request(staffId, "setup_email_requested");

        awaitSynced(staffId);
        assertThat(user(STAFF, staffId).get("enabled").asBoolean()).isTrue();
        assertThat(setupEmails()).singleElement().asString().contains("Update Password", "Configure OTP");
    }

    @Test
    void setupEmailAsksOnlyForMissingCredentials() throws Exception {
        String staffId = createUser(STAFF, true, PASSWORD);
        createAccount(staffId, "STAFF");
        request(staffId, "setup_email_requested");
        awaitSynced(staffId);
        assertThat(setupEmails()).singleElement().asString()
                .contains("Configure OTP").doesNotContain("Update Password");

        email = UUID.randomUUID() + "@example.invalid";
        String completeId = createUser(STAFF, true, PASSWORD, """
                {"type": "otp", "secretData": "{\\"value\\":\\"test-only-otp-seed\\"}",
                 "credentialData": "{\\"subType\\":\\"totp\\",\\"digits\\":6,\\"period\\":30,\\"algorithm\\":\\"HmacSHA1\\"}"}
                """);
        createAccount(completeId, "STAFF");
        request(completeId, "setup_email_requested");
        awaitSynced(completeId);
        assertThat(setupEmails()).isEmpty();
    }

    @Test
    void setupEmailOfADisabledStaffMemberIsSentOnceTheyAreEnabled() throws Exception {
        String staffId = createUser(STAFF, false, null);
        createAccount(staffId, "STAFF");
        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            request(staffId, "setup_email_requested");
            changeStatus(staffId, "DISABLED");
        });
        awaitSynced(staffId);
        assertThat(setupEmails()).isEmpty();

        changeStatus(staffId, "ACTIVE");
        awaitSynced(staffId);
        assertThat(setupEmails()).hasSize(1);
    }

    @Test
    void requestsSurviveAKeycloakOutage() throws Exception {
        String buyerId = createUser(BUYERS, true, PASSWORD);
        JsonNode session = login(BUYERS, "openid");
        assertThat(TestTokens.get(port, "/api/v1/me", accessToken(session)).statusCode()).isEqualTo(200);

        KEYCLOAK.getDockerClient().pauseContainerCmd(KEYCLOAK.getContainerId()).exec();
        try {
            long started = System.nanoTime();
            assertThat(revokeAll("/api/v1/me", session).statusCode()).isEqualTo(202);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4));
            await().atMost(PATIENCE).until(() -> jdbc.queryForObject(
                    "SELECT attempt_count FROM mercato_iam.keycloak_sync_tasks WHERE account_id = ?",
                    Integer.class, buyerId) >= 2);
            assertThat(jdbc.queryForObject(
                    "SELECT last_error FROM mercato_iam.keycloak_sync_tasks WHERE account_id = ?",
                    String.class, buyerId)).isEqualTo("TIMEOUT token");
        } finally {
            KEYCLOAK.getDockerClient().unpauseContainerCmd(KEYCLOAK.getContainerId()).exec();
        }

        awaitSynced(buyerId);
        assertThat(refresh(BUYERS, session)).isEqualTo(400);
    }

    private String createUser(String realm, boolean enabled, String password, String... credentials) throws Exception {
        String allCredentials = String.join(",", credentials);
        if (password != null) {
            allCredentials = "{\"type\": \"password\", \"value\": \"" + password + "\"}"
                    + (allCredentials.isEmpty() ? "" : "," + allCredentials);
        }
        HttpResponse<String> response = KEYCLOAK.admin(realm, "POST", "/users", """
                {"username": "%s", "email": "%s", "firstName": "Test", "lastName": "User", "emailVerified": true,
                 "enabled": %s, "credentials": [%s]}
                """.formatted(email, email, enabled, allCredentials));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        String location = response.headers().firstValue("Location").orElseThrow();
        return location.substring(location.lastIndexOf('/') + 1);
    }

    private static JsonNode user(String realm, String id) throws Exception {
        return JSON.readTree(KEYCLOAK.admin(realm, "GET", "/users/" + id, null).body());
    }

    private void createAccount(String accountId, String realm) {
        new AccountRows(jdbc).create(accountId, realm, "ACTIVE", realm.equals("STAFF") ? "OPS_ADMIN" : "BUYER");
    }

    private JsonNode login(String realm, String scope) throws Exception {
        HttpResponse<String> response = KEYCLOAK.login(realm, email, PASSWORD, scope);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body());
    }

    private static int refresh(String realm, JsonNode session) throws Exception {
        return KEYCLOAK.refresh(realm, session.get("refresh_token").asString()).statusCode();
    }

    private static String accessToken(JsonNode session) {
        return session.get("access_token").asString();
    }

    private HttpResponse<String> revokeAll(String me, JsonNode session) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + me + "/sessions/revoke-all"))
                .header("Authorization", "Bearer " + accessToken(session))
                .POST(HttpRequest.BodyPublishers.noBody())
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    /** Returns the {@code keycloakSync} of the response. */
    private String changeThroughApi(String admin, String accountId, String operation) throws Exception {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(
                        "http://localhost:" + port + "/api/v1/admin/iam/accounts/" + accountId + "/" + operation))
                .header("Authorization", "Bearer " + admin)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"reason\": \"integration test\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body()).get("keycloakSync").asString();
    }

    private JsonNode accountDetail(String admin, String accountId) throws Exception {
        return JSON.readTree(TestTokens.get(port, "/api/v1/admin/iam/accounts/" + accountId, admin).body());
    }

    /** The caller releases the row with {@code rollback()}. */
    private Connection lock(String table, String column, String key) throws SQLException {
        Connection connection = dataSource.getConnection();
        connection.setAutoCommit(false);
        try (Statement statement = connection.createStatement()) {
            statement.execute("SELECT 1 FROM mercato_iam." + table + " WHERE " + column + " = '" + key + "' FOR UPDATE");
        }
        return connection;
    }

    private void awaitWaitingForLock(int transactions) {
        await().pollInterval(Duration.ofMillis(20)).atMost(Duration.ofSeconds(2)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'", Integer.class) == transactions);
    }

    private void awaitSyncedInApi(String admin, String accountId) {
        await().atMost(PATIENCE)
                .until(() -> accountDetail(admin, accountId).get("keycloakSync").asString().equals("SYNCED"));
    }

    private void changeStatus(String accountId, String status) {
        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            jdbc.update("UPDATE mercato_iam.accounts SET status = ?, version = version + 1 WHERE account_id = ?",
                    status, accountId);
            request(accountId, "logout_requested");
        });
    }

    /** The statement of section 5.3 of the database design, for any of the three flags. */
    private void request(String accountId, String flag) {
        jdbc.update("""
                INSERT INTO mercato_iam.keycloak_sync_tasks AS t
                    (account_id, requested_version, synced_version, logout_requested, unlock_requested,
                     setup_email_requested, attempt_count, next_attempt_at, pending_since, updated_at)
                VALUES (?, 1, 0, ?, ?, ?, 0, now(), now(), now())
                ON CONFLICT (account_id) DO UPDATE SET
                    requested_version = t.requested_version + 1,
                    %1$s = TRUE,
                    attempt_count = 0,
                    next_attempt_at = EXCLUDED.next_attempt_at,
                    pending_since = COALESCE(t.pending_since, EXCLUDED.pending_since),
                    updated_at = EXCLUDED.updated_at
                """.formatted(flag), accountId, flag.equals("logout_requested"), flag.equals("unlock_requested"),
                flag.equals("setup_email_requested"));
    }

    private boolean isSynced(String accountId) {
        return jdbc.queryForObject("""
                SELECT requested_version = synced_version FROM mercato_iam.keycloak_sync_tasks WHERE account_id = ?
                """, Boolean.class, accountId);
    }

    private void awaitSynced(String accountId) {
        await().atMost(Duration.ofSeconds(60)).until(() -> isSynced(accountId));
    }

    /** Texts of the messages sent to the current address. */
    private List<String> setupEmails() throws Exception {
        String api = "http://" + MAILPIT.getHost() + ":" + MAILPIT.getMappedPort(8025) + "/api/v1/";
        return getJson(api + "search?query=to:" + email).get("messages").valueStream()
                .map(message -> {
                    try {
                        return getJson(api + "message/" + message.get("ID").asString()).get("Text").asString();
                    } catch (Exception ex) {
                        throw new IllegalStateException(ex);
                    }
                }).toList();
    }

    private static JsonNode getJson(String uri) throws Exception {
        return JSON.readTree(HTTP.send(
                HttpRequest.newBuilder(URI.create(uri)).build(), HttpResponse.BodyHandlers.ofString()).body());
    }
}

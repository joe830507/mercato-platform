package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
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
import tools.jackson.databind.node.ObjectNode;

/** Pulls the events of a real Keycloak, most of them caused on its own login pages. */
@Tag("keycloak")
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.opentelemetry.logging.export.otlp.enabled=false",
                "mercato.iam.event-pull.enabled=true",
                "mercato.iam.event-pull.poll-interval=1s",
                "mercato.iam.event-pull.buyer-client-secret=" + TestKeycloak.AUDIT_SECRET,
                "mercato.iam.event-pull.staff-client-secret=" + TestKeycloak.AUDIT_SECRET,
                "mercato.iam.sync.buyer-client-secret=" + TestKeycloak.SYNC_SECRET,
                "mercato.iam.sync.staff-client-secret=" + TestKeycloak.SYNC_SECRET
        }
)
// Stops the puller with the containers; a cached context would keep polling a database that is gone.
@DirtiesContext
class KeycloakEventPullIntegrationTest {

    private static final String BUYERS = "mercato-buyer";
    private static final String STAFF = "mercato-staff";
    private static final String PASSWORD = "test-only-password";
    private static final Duration PATIENCE = Duration.ofSeconds(30);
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
        registry.add("spring.datasource.url", () -> databaseUrl("instance-a"));
        registry.add("mercato.security.buyer.issuer-uri", () -> KEYCLOAK.issuer(BUYERS));
        registry.add("mercato.security.staff.issuer-uri", () -> KEYCLOAK.issuer(STAFF));
    }

    @Autowired
    private JdbcTemplate jdbc;

    private String email;

    @BeforeEach
    void newEmail() {
        email = UUID.randomUUID() + "@example.invalid";
    }

    @AfterEach
    void nothingIsStoredTwiceOrWithWhatSomebodyTyped() {
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM mercato_iam.audit_logs l
                WHERE l::text LIKE '%@example%' OR l::text ILIKE '%password-%' OR l::text LIKE '%eyJ%'
                """, Integer.class)).as("rows with an email, password or token").isZero();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) - count(DISTINCT source_event_key) FROM mercato_iam.audit_logs", Integer.class))
                .isZero();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM mercato_iam.audit_logs WHERE resource_id = 'unknown' OR actor_id = 'unknown'
                """, Integer.class)).as("events that lack something Keycloak was expected to send").isZero();
    }

    @Test
    void storesWhatABuyerDoesOnTheLoginPages() throws Exception {
        TestBrowser browser = new TestBrowser().open(loginPage(BUYERS, "mercato-storefront", "http://localhost:3000/"));
        browser.click("registration").submit("email", email);
        browser.open(link(1));
        browser.submit("password-new", PASSWORD, "password-confirm", PASSWORD);
        assertThat(browser.isSignedIn()).as(browser.toString()).isTrue();

        TestBrowser forgetful = new TestBrowser().open(
                loginPage(BUYERS, "mercato-storefront", "http://localhost:3000/"));
        forgetful.click("reset-credentials").submit("username", email);
        forgetful.open(link(2));
        forgetful.submit("password-new", PASSWORD + "-2", "password-confirm", PASSWORD + "-2");

        JsonNode session = JSON.readTree(KEYCLOAK.login(BUYERS, email, PASSWORD + "-2", "openid").body());
        String userId = TestKeycloak.claims(session.get("access_token").asString()).get("sub").asString();
        assertThat(KEYCLOAK.logout(BUYERS, session.get("refresh_token").asString())).isEqualTo(204);

        await().atMost(PATIENCE).untilAsserted(() -> assertThat(actions(userId)).containsSubsequence(
                "REGISTER SUCCESS", "PASSWORD_CHANGED SUCCESS initial", "LOGIN SUCCESS",
                "PASSWORD_RESET_REQUESTED SUCCESS", "PASSWORD_CHANGED SUCCESS", "LOGIN SUCCESS", "LOGOUT SUCCESS"));
        assertThat(actions(userId)).filteredOn(action -> action.startsWith("PASSWORD_CHANGED")).hasSize(2);
        assertThat(jdbc.queryForList("""
                SELECT DISTINCT actor_id, actor_role, actor_realm, resource_type, metadata->>'realm' AS realm,
                                ip_address IS NOT NULL AS has_ip, user_agent
                FROM mercato_iam.audit_logs LEFT JOIN mercato_iam.audit_client_info USING (audit_id)
                WHERE resource_id = ?
                """, userId)).as("a buyer who has never used the API").singleElement().satisfies(row -> {
                    assertThat(row).containsEntry("actor_id", userId).containsEntry("actor_role", "NONE")
                            .containsEntry("actor_realm", BUYERS).containsEntry("resource_type", "account")
                            .containsEntry("realm", BUYERS).containsEntry("has_ip", true).containsEntry("user_agent", null);
                });
    }

    @Test
    void storesFailedLoginsAndLockoutsOfKnownAccountsOnly() throws Exception {
        String userId = KEYCLOAK.createUser(BUYERS, email, true, password());
        assertThat(KEYCLOAK.login(BUYERS, "nobody-" + email, "wrong-password-", "openid").statusCode()).isEqualTo(400);
        for (int i = 0; i < 5; i++) {
            assertThat(KEYCLOAK.login(BUYERS, email, "wrong-password-", "openid").statusCode()).isEqualTo(400);
        }

        // The creation is an admin event, which is pulled apart from the user events, so it may come last.
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(actions(userId)).containsExactlyInAnyOrder(
                "KEYCLOAK_ADMIN_CHANGE SUCCESS", "LOGIN FAILED", "LOGIN FAILED", "LOGIN FAILED", "LOGIN FAILED",
                "LOGIN FAILED", "ACCOUNT_LOCKED SUCCESS"));
        // The unknown account failed before the others, so its event has been pulled by now.
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM mercato_iam.audit_logs WHERE metadata->>'error' = 'user_not_found'",
                Integer.class)).isZero();
        assertThat(jdbc.queryForList("""
                SELECT DISTINCT metadata->>'error' AS error, metadata->>'actorVerified' AS verified
                FROM mercato_iam.audit_logs WHERE resource_id = ? AND outcome = 'FAILED'
                """, userId)).containsExactly(Map.of("error", "invalid_user_credentials", "verified", "false"));
        assertThat(jdbc.queryForObject("""
                SELECT actor_id || actor_role || actor_realm FROM mercato_iam.audit_logs
                WHERE resource_id = ? AND action = 'ACCOUNT_LOCKED'
                """, String.class, userId)).isEqualTo("SYSTEMSYSTEMSYSTEM");
    }

    @Test
    void storesHowStaffSetUpAndRemoveTheirSecondFactor() throws Exception {
        String userId = KEYCLOAK.createUser(STAFF, email, true, password());
        TestBrowser browser = new TestBrowser().open(loginPage(STAFF, "mercato-admin", "http://localhost:5173/"));
        browser.submit("username", email, "password", PASSWORD);
        String secret = browser.hidden("totpSecret");
        browser.submit("totp", totp(secret), "userLabel", "test");
        assertThat(browser.isSignedIn()).as(browser.toString()).isTrue();

        String credentials = KEYCLOAK.admin(STAFF, "GET", "/users/" + userId + "/credentials", null).body();
        String otpId = JSON.readTree(credentials).valueStream()
                .filter(credential -> credential.get("type").asString().equals("otp"))
                .findFirst().orElseThrow().get("id").asString();
        browser.open(loginPage(STAFF, "mercato-admin", "http://localhost:5173/")
                + "&kc_action=delete_credential:" + otpId);
        browser.submit("accept", "");

        await().atMost(PATIENCE).untilAsserted(() -> assertThat(actions(userId))
                .contains("MFA_CHANGED SUCCESS", "LOGIN SUCCESS", "MFA_REMOVED SUCCESS"));
    }

    @Test
    void tellsOurOwnChangesFromThoseOfAnAdministrator() throws Exception {
        String userId = KEYCLOAK.createUser(STAFF, email, true, "");
        assertThat(KEYCLOAK.masterAdmin(STAFF, "PUT", "/users/" + userId, "{\"enabled\": false}").statusCode())
                .isEqualTo(204);
        assertThat(KEYCLOAK.masterAdmin(STAFF, "PUT", "", "{\"displayName\": \"Test\"}").statusCode()).isEqualTo(204);
        ObjectNode profile = (ObjectNode) JSON.readTree(
                KEYCLOAK.masterAdmin(STAFF, "GET", "/users/profile", null).body());
        profile.put("unmanagedAttributePolicy", "ADMIN_EDIT");
        assertThat(KEYCLOAK.masterAdmin(STAFF, "PUT", "/users/profile", profile.toString()).statusCode())
                .isEqualTo(200);

        await().atMost(PATIENCE).untilAsserted(() -> {
            assertThat(adminChanges("account", userId)).containsExactly(
                    "SYSTEM SYSTEM CREATE users/" + userId, "KEYCLOAK_ADMIN master UPDATE users/" + userId);
            assertThat(adminChanges("keycloak_realm", STAFF)).containsExactly("KEYCLOAK_ADMIN master UPDATE -");
            assertThat(adminChanges("keycloak_user_profile", STAFF))
                    .containsExactly("KEYCLOAK_ADMIN master UPDATE users/profile");
        });
    }

    @Test
    void catchesUpAfterAnOutageAndRecordsAGapOnlyAfterTheRetention() throws Exception {
        String userId = KEYCLOAK.createUser(BUYERS, email, true, password());
        await().atMost(PATIENCE).until(() -> jdbc.queryForObject("""
                SELECT count(*) FROM mercato_iam.keycloak_event_cursors WHERE pulled_until IS NOT NULL
                """, Integer.class) == 4);
        assertThat(KEYCLOAK.login(BUYERS, email, PASSWORD, "openid").statusCode()).isEqualTo(200);
        KEYCLOAK.getDockerClient().pauseContainerCmd(KEYCLOAK.getContainerId()).exec();
        try {
            // One call may take five seconds, so all pulls have failed after this.
            Thread.sleep(6_000);
            Object stuck = pulledUntil();
            Thread.sleep(2_000);
            assertThat(pulledUntil()).as("a failed pull must not move the cursor").isEqualTo(stuck);
        } finally {
            KEYCLOAK.getDockerClient().unpauseContainerCmd(KEYCLOAK.getContainerId()).exec();
        }
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(actions(userId)).contains("LOGIN SUCCESS"));
        assertThat(gaps()).isEmpty();

        await().atMost(PATIENCE).until(() -> jdbc.update("""
                UPDATE mercato_iam.keycloak_event_cursors SET pulled_until = now() - interval '8 days'
                WHERE realm_type = 'BUYER' AND stream = 'USER' AND lease_owner IS NULL
                """) == 1);
        await().atMost(PATIENCE).untilAsserted(() -> assertThat(gaps()).containsExactly(BUYERS + ":USER"));
    }

    @Test
    void twoInstancesStoreEveryEventOnce() throws Exception {
        String userId = KEYCLOAK.createUser(BUYERS, email, true, password());
        jdbc.execute("CREATE TABLE barred (instance TEXT)");
        jdbc.execute("CREATE TABLE pull_log (instance TEXT, buyer_logins BOOLEAN, overlapping BOOLEAN)");
        // Refuses the lease to a barred instance. Left to their timers, one instance may win for a very long time.
        jdbc.execute("""
                CREATE FUNCTION log_pull() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.lease_owner IS NOT NULL AND NEW.lease_owner IS DISTINCT FROM OLD.lease_owner THEN
                        IF EXISTS (SELECT 1 FROM public.barred WHERE instance = current_setting('application_name')) THEN
                            RETURN NULL;
                        END IF;
                        INSERT INTO public.pull_log VALUES (current_setting('application_name'),
                                OLD.realm_type = 'BUYER' AND OLD.stream = 'USER', OLD.lease_owner IS NOT NULL);
                    END IF;
                    RETURN NEW;
                END $$
                """);
        jdbc.execute("""
                CREATE TRIGGER log_pull BEFORE UPDATE ON mercato_iam.keycloak_event_cursors
                FOR EACH ROW EXECUTE FUNCTION log_pull()
                """);
        int logins = 0;
        try (ConfigurableApplicationContext second = startSecondInstance()) {
            assertThat(second.isRunning()).isTrue();
            // First each instance pulls alone and reads again what the other has stored, then both compete.
            for (String barred : List.of("instance-a", "instance-b", "nobody")) {
                jdbc.update("DELETE FROM barred");
                jdbc.update("INSERT INTO barred VALUES (?)", barred);
                // A new lease shows that the barred instance has finished its pull and that the other one is pulling.
                int before = buyerLoginPulls(barred);
                await().atMost(PATIENCE).until(() -> buyerLoginPulls(barred) > before);
                for (int i = 0; i < 5; i++) {
                    KEYCLOAK.accessToken(BUYERS, email, PASSWORD);
                    logins++;
                }
                int expected = logins;
                await().atMost(PATIENCE).untilAsserted(() -> assertThat(actions(userId))
                        .filteredOn("LOGIN SUCCESS"::equals).hasSize(expected));
            }
        } finally {
            jdbc.execute("DROP TRIGGER log_pull ON mercato_iam.keycloak_event_cursors");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pull_log WHERE overlapping", Integer.class))
                .as("leases taken from a running instance").isZero();
    }

    /** How often an instance other than the given one has leased the cursor of the buyers' user events. */
    private int buyerLoginPulls(String otherThan) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM pull_log WHERE buyer_logins AND instance <> ?", Integer.class, otherThan);
    }

    private static ConfigurableApplicationContext startSecondInstance() {
        return new SpringApplicationBuilder(MercatoApplication.class)
                .web(WebApplicationType.NONE)
                .run(
                        "--spring.datasource.url=" + databaseUrl("instance-b"),
                        "--spring.datasource.username=" + POSTGRES.getUsername(),
                        "--spring.datasource.password=" + POSTGRES.getPassword(),
                        "--spring.data.redis.host=" + REDIS.getHost(),
                        "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                        "--mercato.security.buyer.issuer-uri=" + KEYCLOAK.issuer(BUYERS),
                        "--mercato.security.staff.issuer-uri=" + KEYCLOAK.issuer(STAFF),
                        "--mercato.iam.event-pull.enabled=true",
                        "--mercato.iam.event-pull.poll-interval=1s",
                        "--mercato.iam.event-pull.buyer-client-secret=" + TestKeycloak.AUDIT_SECRET,
                        "--mercato.iam.event-pull.staff-client-secret=" + TestKeycloak.AUDIT_SECRET,
                        "--mercato.iam.sync.buyer-client-secret=" + TestKeycloak.SYNC_SECRET,
                        "--mercato.iam.sync.staff-client-secret=" + TestKeycloak.SYNC_SECRET,
                        "--mercato.outbox.relay-scheduling-enabled=false",
                        "--management.otlp.metrics.export.enabled=false",
                        "--management.tracing.export.otlp.enabled=false",
                        "--management.opentelemetry.logging.export.otlp.enabled=false"
                );
    }

    private static String databaseUrl(String instance) {
        String url = POSTGRES.getJdbcUrl();
        return url + (url.contains("?") ? "&" : "?") + "ApplicationName=" + instance;
    }

    private static String loginPage(String realm, String client, String redirect) {
        // The verifier does not matter, because no test exchanges the code.
        return KEYCLOAK.issuer(realm) + "/protocol/openid-connect/auth?response_type=code&scope=openid&client_id="
                + client + "&redirect_uri=" + redirect + "&code_challenge_method=S256&code_challenge="
                + "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
    }

    /** The link in the given message to the current address, counted from 1. */
    private String link(int message) throws Exception {
        await().atMost(PATIENCE).until(() -> MAILPIT.messagesTo(email).size() >= message);
        // Mailpit lists the newest message first.
        Matcher link = Pattern.compile("http://\\S+action-token\\S+").matcher(MAILPIT.messagesTo(email).getFirst());
        assertThat(link.find()).isTrue();
        return link.group();
    }

    private static String password() {
        return "{\"type\": \"password\", \"value\": \"" + PASSWORD + "\"}";
    }

    /** RFC 6238 with the defaults: SHA-1, 30 seconds, 6 digits. */
    private static String totp(String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
        byte[] hash = mac.doFinal(ByteBuffer.allocate(8).putLong(System.currentTimeMillis() / 30_000).array());
        int code = ByteBuffer.wrap(hash, hash[hash.length - 1] & 0xf, 4).getInt() & 0x7fffffff;
        return "%06d".formatted(code % 1_000_000);
    }

    private List<String> actions(String userId) {
        return jdbc.queryForList("""
                SELECT action || ' ' || outcome || CASE WHEN metadata->>'initialCredential' = 'true'
                    THEN ' initial' ELSE '' END
                FROM mercato_iam.audit_logs WHERE resource_type = 'account' AND resource_id = ?
                ORDER BY occurred_at, audit_id
                """, String.class, userId);
    }

    private List<String> adminChanges(String resourceType, String resourceId) {
        return jdbc.queryForList("""
                SELECT actor_role || ' ' || actor_realm || ' ' || (metadata->>'operationType') || ' '
                    || COALESCE(metadata->>'resourcePath', '-')
                FROM mercato_iam.audit_logs
                WHERE action = 'KEYCLOAK_ADMIN_CHANGE' AND resource_type = ? AND resource_id = ? ORDER BY occurred_at
                """, String.class, resourceType, resourceId);
    }

    private List<String> gaps() {
        return jdbc.queryForList(
                "SELECT resource_id FROM mercato_iam.audit_logs WHERE action = 'AUDIT_EVENT_GAP'", String.class);
    }

    private Object pulledUntil() {
        return jdbc.queryForList(
                "SELECT pulled_until FROM mercato_iam.keycloak_event_cursors ORDER BY realm_type, stream");
    }
}

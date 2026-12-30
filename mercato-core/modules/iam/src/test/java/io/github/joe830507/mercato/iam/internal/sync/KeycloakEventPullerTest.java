package io.github.joe830507.mercato.iam.internal.sync;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.github.joe830507.mercato.iam.api.ActorRealm;
import io.github.joe830507.mercato.iam.internal.audit.AuditLogRepository;
import io.github.joe830507.mercato.iam.internal.audit.DefaultAuditLogWriter;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Covers paging, retries, leases and gaps with a clock the test moves and a stand-in for Keycloak that filters and
 * pages like the real one. {@code KeycloakEventPullIntegrationTest} covers the real Keycloak.
 */
@Testcontainers
class KeycloakEventPullerTest {

    private static final Instant START = Instant.parse("2026-12-30T12:00:00Z");
    private static final Duration INTERVAL = Duration.ofSeconds(30);
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final String GOOD_SETTINGS = """
            {"eventsEnabled": true, "eventsExpiration": 604800, "adminEventsEnabled": true,
             "adminEventsDetailsEnabled": false,
             "enabledEventTypes": ["REGISTER", "LOGIN", "LOGIN_ERROR", "USER_DISABLED_BY_TEMPORARY_LOCKOUT", "LOGOUT",
                                   "UPDATE_CREDENTIAL", "REMOVE_CREDENTIAL", "SEND_RESET_PASSWORD", "VERIFY_EMAIL"]}
            """;

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    private static PGSimpleDataSource dataSource;
    private static DSLContext dsl;

    private final MovableClock clock = new MovableClock();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final List<JsonNode> events = new CopyOnWriteArrayList<>();
    private final AtomicInteger pages = new AtomicInteger();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private volatile String settings = GOOD_SETTINGS;
    /** Called before a page is sent, with its number from 1. */
    private volatile IntConsumer beforePage = page -> { };
    private volatile int failingPage;
    private volatile int failingStatus = 500;
    private volatile String failingBody = "{}";
    private HttpServer server;
    private KeycloakEventPuller puller;

    @BeforeAll
    static void migrate() {
        dataSource = new PGSimpleDataSource();
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUser(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        Flyway.configure().dataSource(dataSource).schemas("mercato_iam")
                .locations("classpath:db/migration/iam").load().migrate();
        dsl = DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES);
    }

    @BeforeEach
    void start() throws IOException {
        dsl.execute("""
                SET session_replication_role = replica;
                DELETE FROM mercato_iam.audit_client_info;
                DELETE FROM mercato_iam.audit_logs;
                DELETE FROM mercato_iam.account_roles;
                DELETE FROM mercato_iam.accounts;
                UPDATE mercato_iam.keycloak_event_cursors
                SET pulled_until = NULL, last_success_at = NULL, lease_owner = NULL, lease_until = NULL;
                SET session_replication_role = DEFAULT;
                """);
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(executor);
        server.createContext("/realms/", exchange -> {
            String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String user = form.contains("client_id=sync") ? "sync-user" : "reader-user";
            String claims = Base64.getUrlEncoder().withoutPadding()
                    .encodeToString("{\"sub\":\"%s\"}".formatted(user).getBytes(StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"access_token\":\"e30." + claims + ".x\"}");
        });
        server.createContext("/admin/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.endsWith("/config")) {
                respond(exchange, 200, settings);
                return;
            }
            int page = pages.incrementAndGet();
            beforePage.accept(page);
            if (page == failingPage) {
                respond(exchange, failingStatus, failingBody);
            } else {
                respond(exchange, 200, JSON.writeValueAsString(
                        select(exchange.getRequestURI().getQuery(), path.endsWith("/admin-events"))));
            }
        });
        server.start();
        puller = newPuller();
        Logger logger = (Logger) LoggerFactory.getLogger(KeycloakEventPuller.class);
        logs.start();
        logger.addAppender(logs);
    }

    @AfterEach
    void stop() {
        ((Logger) LoggerFactory.getLogger(KeycloakEventPuller.class)).detachAppender(logs);
        server.stop(0);
        executor.shutdownNow();
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "REGISTER, -, REGISTER, SUCCESS, false",
            "LOGIN, -, LOGIN, SUCCESS, -",
            "LOGIN_ERROR, -, LOGIN, FAILED, false",
            "LOGOUT, -, LOGOUT, SUCCESS, -",
            "SEND_RESET_PASSWORD, -, PASSWORD_RESET_REQUESTED, SUCCESS, false",
            "UPDATE_CREDENTIAL, password, PASSWORD_CHANGED, SUCCESS, -",
            "UPDATE_CREDENTIAL, otp, MFA_CHANGED, SUCCESS, -",
            "REMOVE_CREDENTIAL, otp, MFA_REMOVED, SUCCESS, -"
    })
    void storesUserEvents(String type, String credential, String action, String outcome, String actorVerified) {
        account("user-1", "OPS_ADMIN", "SUPER_ADMIN");
        event("e1", type, "user-1", START.minusSeconds(60), credential == null
                ? "" : "\"credential_type\": \"" + credential + "\"");

        assertThat(puller.pull(ActorRealm.STAFF, KeycloakEventStream.USER)).isTrue();

        Record row = auditLogs().getFirst();
        assertThat(row.get("action")).isEqualTo(action);
        assertThat(row.get("outcome")).isEqualTo(outcome);
        assertThat(row.get("actor_id")).isEqualTo("user-1");
        assertThat(row.get("actor_role")).isEqualTo("SUPER_ADMIN");
        assertThat(row.get("actor_realm")).isEqualTo("mercato-staff");
        assertThat(row.get("resource_type")).isEqualTo("account");
        assertThat(row.get("resource_id")).isEqualTo("user-1");
        assertThat(row.get("source")).isEqualTo("KEYCLOAK");
        assertThat(row.get("source_event_key")).isEqualTo("kc_e1");
        assertThat(row.get("correlation_id")).isEqualTo("kc_e1");
        assertThat(row.get("occurred_at", Instant.class)).isEqualTo(START.minusSeconds(60));
        assertThat(row.get("ip_address")).isEqualTo("192.0.2.1");
        assertThat(row.get("reason")).isNull();
        assertThat(row.get("before_state")).isNull();
        JsonNode metadata = metadata(row);
        assertThat(metadata.path("realm").asString("")).isEqualTo("mercato-staff");
        assertThat(metadata.path("actorVerified").isMissingNode() ? null : metadata.path("actorVerified").toString())
                .isEqualTo(actorVerified);
        assertThat(metadata.path("error").asString("")).isEqualTo(type.equals("LOGIN_ERROR") ? "bad" : "");
        assertThat(row.toString()).doesNotContain("typed-by-user");
    }

    @Test
    void storesLockoutsAsDoneByTheSystemAndUsersWithoutAnAccountAsNone() {
        event("e1", "USER_DISABLED_BY_TEMPORARY_LOCKOUT", "user-1", START.minusSeconds(60), "");
        event("e2", "LOGIN", "user-1", START.minusSeconds(50), "");

        puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER);

        assertThat(auditLogs()).satisfiesExactly(
                lockout -> {
                    assertThat(lockout.get("action")).isEqualTo("ACCOUNT_LOCKED");
                    assertThat(List.of(lockout.get("actor_id"), lockout.get("actor_role"), lockout.get("actor_realm")))
                            .containsOnly("SYSTEM");
                    assertThat(lockout.get("resource_id")).isEqualTo("user-1");
                    assertThat(metadata(lockout).path("realm").asString()).isEqualTo("mercato-buyer");
                },
                login -> assertThat(login.get("actor_role")).isEqualTo("NONE"));
        assertThat(counter("mercato_iam_account_locked_total")).isEqualTo(1);
    }

    @Test
    void loginFailuresWithoutAnAccountAreOnlyLoggedAndOnlyOnce() {
        event("known", "LOGIN_ERROR", "user-1", START.minusSeconds(60), "");
        event("anonymous", "LOGIN_ERROR", "", START.minusSeconds(50), "");

        puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER);
        clock.advance(INTERVAL);
        puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER);
        clock.advance(INTERVAL);
        // Another instance does not know what this one has logged.
        newPuller().pull(ActorRealm.BUYER, KeycloakEventStream.USER);

        assertThat(keys()).containsExactly("kc_known");
        assertThat(counter("mercato_iam_login_failed_total")).isEqualTo(2);
        assertThat(logs.list).extracting(ILoggingEvent::getFormattedMessage)
                .filteredOn(message -> message.startsWith("LOGIN_FAILED"))
                .satisfiesExactly(
                        known -> assertThat(known).contains("account_known=true"),
                        anonymous -> assertThat(anonymous)
                                .contains("realm=mercato-buyer", "ip=192.0.2.1", "error=bad", "account_known=false"));
        assertThat(logs.list.toString()).doesNotContain("typed-by-user");
    }

    @Test
    void marksOnlyTheFirstPasswordAfterRegistrationAsInitial() {
        event("e1", "REGISTER", "user-1", START.minusSeconds(60), "");
        event("e2", "UPDATE_CREDENTIAL", "user-1", START.minusSeconds(50), "\"credential_type\": \"password\"");
        event("e3", "UPDATE_CREDENTIAL", "user-1", START.minusSeconds(40), "\"credential_type\": \"password\"");
        event("e4", "UPDATE_CREDENTIAL", "user-2", START.minusSeconds(30), "\"credential_type\": \"password\"");

        puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER);

        assertThat(auditLogs()).extracting(row -> metadata(row).path("initialCredential").asBoolean(false))
                .containsExactly(false, true, false, false);
    }

    @Test
    void storesAdminEvents() {
        adminEvent("person", "realm-1", "admin-1", "USER", "users/user-1/role-mappings/realm");
        adminEvent("master", "realm-0", "admin-0", "REALM", null);
        adminEvent("sync", "realm-1", "sync-user", "USER", "users/user-2");
        adminEvent("role", "realm-1", "admin-1", "REALM_ROLE", "roles/tmp");
        adminEvent("action", "realm-1", "admin-1", "REALM", "logout-all");
        adminEvent("profile", "realm-1", "admin-1", "USER_PROFILE", "users/profile");

        puller.pull(ActorRealm.STAFF, KeycloakEventStream.ADMIN);

        assertThat(auditLogs()).extracting(row -> Arrays.asList(row.get("actor_id"), row.get("actor_role"),
                row.get("actor_realm"), row.get("resource_type"), row.get("resource_id"),
                metadata(row).path("resourcePath").asString(null))).containsExactly(
                Arrays.asList("admin-1", "KEYCLOAK_ADMIN", "mercato-staff", "account", "user-1",
                        "users/user-1/role-mappings/realm"),
                Arrays.asList("admin-0", "KEYCLOAK_ADMIN", "master", "keycloak_realm", "mercato-staff", null),
                Arrays.asList("SYSTEM", "SYSTEM", "SYSTEM", "account", "user-2", "users/user-2"),
                Arrays.asList("admin-1", "KEYCLOAK_ADMIN", "mercato-staff", "keycloak_realm_role", "tmp", "roles/tmp"),
                Arrays.asList("admin-1", "KEYCLOAK_ADMIN", "mercato-staff", "keycloak_realm", "mercato-staff",
                        "logout-all"),
                Arrays.asList("admin-1", "KEYCLOAK_ADMIN", "mercato-staff", "keycloak_user_profile", "mercato-staff",
                        "users/profile"));
        assertThat(auditLogs()).allSatisfy(row -> {
            assertThat(row.get("action")).isEqualTo("KEYCLOAK_ADMIN_CHANGE");
            assertThat(row.get("ip_address")).isEqualTo("192.0.2.2");
            assertThat(metadata(row).path("operationType").asString()).isEqualTo("UPDATE");
        });
    }

    @Test
    void keepsIncompleteEvents() {
        events.add(JSON.readTree("{\"type\": \"LOGOUT\", \"time\": %d}".formatted(START.toEpochMilli() - 2)));
        events.add(JSON.readTree("{\"type\": \"LOGIN\", \"time\": %d}".formatted(START.toEpochMilli() - 1)));

        puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER);
        clock.advance(INTERVAL);
        puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER);

        assertThat(auditLogs()).hasSize(2).allSatisfy(row -> {
            assertThat(row.get("resource_id")).isEqualTo("unknown");
            assertThat(row.get("source_event_key", String.class)).startsWith("kc_");
        });
    }

    @Test
    void readsAllPagesWhileEventsExpireAndArrive() {
        // More events in one millisecond than fit on a page.
        for (int i = 0; i < 130; i++) {
            event("same-" + i, "LOGIN", "user-1", START.minusSeconds(100), "");
        }
        for (int i = 0; i < 200; i++) {
            event("e" + i, "LOGIN", "user-1", START.minusSeconds(90).plusMillis(i), "");
        }
        beforePage = page -> {
            if (page == 4) {
                events.removeIf(event -> event.path("id").asString().startsWith("same-"));
                event("late", "LOGIN", "user-1", START.minusSeconds(95), "");
            }
        };

        puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER);
        assertThat(keys()).hasSize(330);

        clock.advance(INTERVAL);
        puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER);
        assertThat(keys()).as("the next pull overlaps").hasSize(331).contains("kc_late").doesNotHaveDuplicates();
    }

    @ParameterizedTest
    @CsvSource({"500, {}", "401, {}", "200, not json", "200, {}", "200, '[{\"id\": \"no-time\"}]'"})
    void aFailureKeepsTheCursorAndTheNextPullCompletesWithoutDuplicates(int status, String body) {
        for (int i = 0; i < 250; i++) {
            event("e" + i, "LOGIN", "user-1", START.minusSeconds(90).plusMillis(i), "");
        }
        failingPage = 2;
        failingStatus = status;
        failingBody = body;

        assertThat(puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER)).isFalse();

        assertThat(keys()).as("the first page is committed").hasSize(100);
        assertThat(cursor("BUYER", "USER").get("pulled_until")).isNull();
        assertThat(cursor("BUYER", "USER").get("lease_owner")).isNull();
        clock.advance(Duration.ofMinutes(11));
        puller.refreshLag();
        assertThat(lag()).isEqualTo(660);

        assertThat(puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER)).isTrue();
        assertThat(keys()).hasSize(250).doesNotHaveDuplicates();
        puller.refreshLag();
        assertThat(lag()).isZero();
    }

    @Test
    void anUnreachableKeycloakOfOneRealmDoesNotAffectTheOther() {
        event("e1", "LOGIN", "user-1", START.minusSeconds(1), "");
        failingPage = 1;
        assertThat(puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER)).isFalse();
        assertThat(puller.pull(ActorRealm.STAFF, KeycloakEventStream.USER)).isTrue();
        assertThat(cursor("STAFF", "USER").get("pulled_until", Instant.class)).isEqualTo(START);
    }

    @Test
    void recordsAGapOnlyWhenEventsHaveExpiredUnseen() {
        // The first pull and quiet weeks leave no gap.
        puller.pull(ActorRealm.STAFF, KeycloakEventStream.ADMIN);
        clock.advance(Duration.ofDays(7));
        puller.pull(ActorRealm.STAFF, KeycloakEventStream.ADMIN);
        assertThat(auditLogs()).isEmpty();
        Instant from = clock.instant();

        clock.advance(Duration.ofDays(7).plusMillis(1));
        failingPage = pages.get() + 1;
        assertThat(puller.pull(ActorRealm.STAFF, KeycloakEventStream.ADMIN)).isFalse();
        assertThat(auditLogs()).as("only together with the cursor").isEmpty();
        assertThat(puller.pull(ActorRealm.STAFF, KeycloakEventStream.ADMIN)).isTrue();
        clock.advance(INTERVAL);
        puller.pull(ActorRealm.STAFF, KeycloakEventStream.ADMIN);

        assertThat(auditLogs()).singleElement().satisfies(row -> {
            assertThat(row.get("action")).isEqualTo("AUDIT_EVENT_GAP");
            assertThat(row.get("outcome")).isEqualTo("FAILED");
            assertThat(row.get("actor_id")).isEqualTo("SYSTEM");
            assertThat(row.get("source")).isEqualTo("KEYCLOAK");
            assertThat(row.get("source_event_key")).isEqualTo("gap:mercato-staff:ADMIN:" + from.toEpochMilli());
            assertThat(row.get("correlation_id")).isEqualTo(row.get("source_event_key"));
            assertThat(row.get("occurred_at", Instant.class)).isEqualTo(from);
            assertThat(row.get("resource_type")).isEqualTo("keycloak_event_stream");
            assertThat(row.get("resource_id")).isEqualTo("mercato-staff:ADMIN");
            assertThat(metadata(row).path("gapTo").asString()).isEqualTo(from.plusMillis(1).toString());
        });
        assertThat(counter("mercato_iam_event_pull_gap_total")).isEqualTo(1);
    }

    @Test
    void readsThePreviousDayAgainOnceADay() {
        clock.now = Instant.parse("2026-12-30T23:00:00Z");
        puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER);
        // Stored by Keycloak only now, much later than the overlap allows for.
        event("missed", "LOGIN", "user-1", Instant.parse("2026-12-30T10:00:00Z"), "");
        clock.now = Instant.parse("2026-12-31T00:59:00Z");
        puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER);
        assertThat(keys()).isEmpty();

        clock.now = Instant.parse("2026-12-31T01:00:00Z");
        puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER);

        assertThat(keys()).containsExactly("kc_missed");
        assertThat(counter("mercato_iam_event_pull_gap_total")).isEqualTo(1);
        int before = pages.get();
        clock.advance(INTERVAL);
        puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER);
        assertThat(pages.get()).as("not again the same day").isEqualTo(before + 1);
    }

    @Test
    void instancesShareTheIntervalAndOnlyOnePullsAtATime() {
        KeycloakEventPuller other = newPuller();
        List<Boolean> meanwhile = new ArrayList<>();
        event("e1", "LOGIN", "user-1", START.minusSeconds(1), "");
        beforePage = page -> {
            meanwhile.add(other.pull(ActorRealm.BUYER, KeycloakEventStream.USER));
            // Fails if the pulling instance holds a lock, and so a transaction, while it waits for Keycloak.
            dsl.transaction(tx -> tx.dsl().fetch(
                    "SELECT 1 FROM mercato_iam.keycloak_event_cursors FOR UPDATE NOWAIT"));
        };

        assertThat(puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER)).isTrue();
        assertThat(meanwhile).containsExactly(false);
        assertThat(other.pull(ActorRealm.BUYER, KeycloakEventStream.USER)).as("just pulled").isFalse();
        clock.advance(INTERVAL);
        beforePage = page -> { };
        assertThat(other.pull(ActorRealm.BUYER, KeycloakEventStream.USER)).isTrue();
        assertThat(keys()).containsExactly("kc_e1");
    }

    @Test
    void anInstanceThatLostItsLeaseWritesNothing() {
        KeycloakEventPuller other = newPuller();
        event("e1", "LOGIN", "user-1", START.minusSeconds(1), "");
        beforePage = page -> {
            if (page == 1) {
                clock.advance(Duration.ofSeconds(61));
                assertThat(other.pull(ActorRealm.BUYER, KeycloakEventStream.USER)).isTrue();
                event("e2", "LOGIN", "user-1", START, "");
            }
        };

        assertThat(puller.pull(ActorRealm.BUYER, KeycloakEventStream.USER)).isFalse();

        assertThat(keys()).as("only what the other instance has stored").containsExactly("kc_e1");
        assertThat(cursor("BUYER", "USER").get("pulled_until", Instant.class)).isEqualTo(START.plusSeconds(61));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "USER \"eventsEnabled\": true->\"eventsEnabled\": false",
            "USER 604800->86400",
            "USER \"LOGOUT\",->",
            "ADMIN \"adminEventsEnabled\": true->\"adminEventsEnabled\": false",
            "ADMIN \"adminEventsDetailsEnabled\": false->\"adminEventsDetailsEnabled\": true"
    })
    void reportsWrongSettingsAndPullsAnyway(String change) {
        KeycloakEventStream stream = KeycloakEventStream.valueOf(change.substring(0, change.indexOf(' ')));
        String[] replacement = change.substring(change.indexOf(' ') + 1).split("->", -1);
        settings = GOOD_SETTINGS.replace(replacement[0], replacement[1]);
        assertThat(settings).isNotEqualTo(GOOD_SETTINGS);

        assertThat(puller.pull(ActorRealm.BUYER, stream)).isTrue();

        assertThat(counter("mercato_iam_event_settings_mismatch_total")).isEqualTo(1);
    }

    private KeycloakEventPuller newPuller() {
        String issuer = "http://127.0.0.1:" + server.getAddress().getPort() + "/realms/test";
        KeycloakAdminClient reader = new KeycloakAdminClient(JSON, issuer, "reader", "test-only");
        KeycloakAdminClient sync = new KeycloakAdminClient(JSON, issuer, "sync", "test-only");
        KeycloakEventCursorRepository cursors = new KeycloakEventCursorRepository(dsl, clock);
        AuditLogRepository auditLogs = new AuditLogRepository(dsl, JSON);
        return new KeycloakEventPuller(
                cursors,
                new KeycloakEventRecorder(dsl, cursors, auditLogs,
                        new DefaultAuditLogWriter(auditLogs, JSON, clock, meters),
                        new DataSourceTransactionManager(dataSource)),
                Map.of(ActorRealm.BUYER, reader, ActorRealm.STAFF, reader),
                Map.of(ActorRealm.BUYER, sync, ActorRealm.STAFF, sync),
                INTERVAL, clock, meters);
    }

    private void event(String id, String type, String userId, Instant time, String details) {
        events.add(JSON.readTree("""
                {"id": "%s", "type": "%s", "time": %d, "ipAddress": "192.0.2.1" %s %s,
                 "details": {"username": "typed-by-user" %s}}
                """.formatted(id, type, time.toEpochMilli(),
                userId.isEmpty() ? "" : ", \"userId\": \"" + userId + "\"",
                type.equals("LOGIN_ERROR") ? ", \"error\": \"bad\"" : "",
                details.isEmpty() ? "" : ", " + details)));
    }

    private void adminEvent(String id, String actorRealmId, String actorId, String resourceType, String path) {
        events.add(JSON.readTree("""
                {"id": "%s", "time": %d, "realmId": "realm-1", "operationType": "UPDATE", "resourceType": "%s" %s,
                 "authDetails": {"realmId": "%s", "userId": "%s", "ipAddress": "192.0.2.2"}}
                """.formatted(id, START.minusSeconds(60).toEpochMilli() + events.size(), resourceType,
                path == null ? "" : ", \"resourcePath\": \"" + path + "\"", actorRealmId, actorId)));
    }

    /** Filters, sorts and pages like Keycloak 26.8.4. */
    private List<JsonNode> select(String query, boolean admin) {
        Map<String, List<String>> parameters = Arrays.stream(query.split("&")).map(pair -> pair.split("=", 2))
                .collect(Collectors.groupingBy(pair -> pair[0],
                        Collectors.mapping(pair -> pair[1], Collectors.toList())));
        assertThat(parameters.get("direction")).containsExactly("asc");
        Set<String> types = Set.copyOf(parameters.getOrDefault("type", List.of()));
        long from = Long.parseLong(parameters.get("dateFrom").getFirst());
        long to = Long.parseLong(parameters.get("dateTo").getFirst());
        return events.stream()
                .filter(event -> admin != event.has("type"))
                .filter(event -> types.isEmpty() || types.contains(event.path("type").asString("")))
                .filter(event -> event.path("time").asLong() >= from && event.path("time").asLong() <= to)
                .sorted(Comparator.comparingLong(event -> event.path("time").asLong()))
                .limit(Long.parseLong(parameters.get("max").getFirst()))
                .toList();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void account(String id, String... roles) {
        dsl.execute("""
                INSERT INTO mercato_iam.accounts (account_id, realm_type, status, version, created_at, updated_at)
                VALUES (?, 'STAFF', 'ACTIVE', 1, now(), now())
                """, id);
        for (String role : roles) {
            dsl.execute("""
                    INSERT INTO mercato_iam.account_roles
                        (assignment_id, account_id, role_id, realm_type, scope_type, granted_by, created_at)
                    SELECT gen_random_uuid(), ?, role_id, realm_type, scope_type, 'test', now()
                    FROM mercato_iam.roles WHERE role_code = ?
                    """, id, role);
        }
    }

    private static List<Record> auditLogs() {
        return List.copyOf(dsl.fetch("""
                SELECT * FROM mercato_iam.audit_logs LEFT JOIN mercato_iam.audit_client_info USING (audit_id)
                ORDER BY occurred_at, source_event_key
                """));
    }

    private static List<String> keys() {
        return auditLogs().stream().map(row -> row.get("source_event_key", String.class)).toList();
    }

    private static JsonNode metadata(Record row) {
        return JSON.readTree(row.get("metadata", String.class));
    }

    private static Record cursor(String realm, String stream) {
        return dsl.fetchSingle(
                "SELECT * FROM mercato_iam.keycloak_event_cursors WHERE realm_type = ? AND stream = ?", realm, stream);
    }

    private double counter(String name) {
        return meters.get(name).counters().stream().mapToDouble(counter -> counter.count()).sum();
    }

    private double lag() {
        return meters.get("mercato_iam_event_pull_lag_seconds")
                .tags("realm", "mercato-buyer", "stream", "USER").gauge().value();
    }

    private static final class MovableClock extends Clock {

        private volatile Instant now = START;

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}

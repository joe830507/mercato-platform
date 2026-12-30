package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.sun.net.httpserver.HttpServer;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Two complete applications share one database. A trigger records which of them claims and completes each task, and a
 * stand-in for Keycloak notices overlapping calls about the same account.
 */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "mercato.security.authorization-source=database",
                "mercato.iam.sync.enabled=true",
                "mercato.iam.sync.buyer-client-secret=test-only",
                "mercato.iam.sync.staff-client-secret=test-only",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.opentelemetry.logging.export.otlp.enabled=false"
        }
)
// Stops the worker with the containers; a cached context would keep polling a database that is gone.
@DirtiesContext
class KeycloakSyncMultipleInstancesIntegrationTest {

    private static final int ACCOUNTS = 60;
    private static final int ROUNDS = 5;

    private static final ExecutorService EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();
    private static final Set<String> IN_PROGRESS = ConcurrentHashMap.newKeySet();
    private static final Queue<String> OVERLAPS = new ConcurrentLinkedQueue<>();
    private static final Map<String, AtomicInteger> LOGOUTS = new ConcurrentHashMap<>();
    private static final HttpServer KEYCLOAK = keycloak();

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
        registry.add("spring.datasource.url", () -> databaseUrl("instance-a"));
        registry.add("mercato.security.buyer.issuer-uri", () -> issuer("mercato-buyer"));
        registry.add("mercato.security.staff.issuer-uri", () -> issuer("mercato-staff"));
    }

    @Autowired
    private JdbcTemplate jdbc;

    @AfterAll
    static void stopKeycloak() {
        KEYCLOAK.stop(0);
        EXECUTOR.shutdownNow();
    }

    @Test
    void noTaskIsProcessedByBothInstances() throws Exception {
        recordClaimsAndCompletions();
        jdbc.update("""
                INSERT INTO mercato_iam.accounts (account_id, realm_type, status, version, created_at, updated_at)
                SELECT 'buyer-' || n, 'BUYER', 'ACTIVE', 1, now(), now() FROM generate_series(1, ?) n
                """, ACCOUNTS);

        try (ConfigurableApplicationContext second = startSecondInstance()) {
            assertThat(second.isRunning()).isTrue();
            requestLogoutOfEveryone();
            awaitAllSynced();

            assertThat(jdbc.queryForObject("SELECT count(*) FROM sync_log WHERE action = 'CLAIM'", Integer.class))
                    .as("claims").isEqualTo(ACCOUNTS);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM sync_log WHERE action = 'COMPLETE'", Integer.class))
                    .as("completions").isEqualTo(ACCOUNTS);
            assertThat(LOGOUTS).hasSize(ACCOUNTS).allSatisfy((account, count) -> assertThat(count).hasValue(1));

            // New requests that arrive while both instances are at work.
            for (int i = 0; i < ROUNDS; i++) {
                requestLogoutOfEveryone();
                Thread.sleep(150);
            }
            awaitAllSynced();
        }

        assertThat(jdbc.queryForList("SELECT DISTINCT instance FROM sync_log WHERE action = 'COMPLETE' ORDER BY 1",
                String.class)).as("both took part").containsExactly("instance-a", "instance-b");
        assertThat(jdbc.queryForList("""
                SELECT account_id, version FROM sync_log WHERE action = 'COMPLETE'
                GROUP BY account_id, version HAVING count(*) > 1
                """)).as("versions completed twice").isEmpty();
        assertThat(jdbc.queryForList("""
                SELECT lease_owner FROM sync_log GROUP BY lease_owner
                HAVING count(DISTINCT instance) > 1 OR count(*) <> 2
                """)).as("claims not completed exactly once by the same instance").isEmpty();
        assertThat(OVERLAPS).as("accounts both instances worked on at the same time").isEmpty();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM mercato_iam.keycloak_sync_tasks WHERE requested_version <> ?
                """, Integer.class, ROUNDS + 1)).as("lost leases, which add a version").isZero();
    }

    private void recordClaimsAndCompletions() {
        jdbc.execute("""
                CREATE TABLE sync_log (action TEXT, account_id TEXT, version BIGINT, lease_owner TEXT, instance TEXT)
                """);
        jdbc.execute("""
                CREATE FUNCTION log_sync() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    IF NEW.lease_owner IS NOT NULL AND NEW.lease_owner IS DISTINCT FROM OLD.lease_owner THEN
                        INSERT INTO public.sync_log VALUES ('CLAIM', NEW.account_id, NEW.requested_version,
                            NEW.lease_owner, current_setting('application_name'));
                    ELSIF NEW.lease_owner IS NULL AND OLD.lease_owner IS NOT NULL THEN
                        INSERT INTO public.sync_log VALUES ('COMPLETE', NEW.account_id, NEW.synced_version,
                            OLD.lease_owner, current_setting('application_name'));
                    END IF;
                    RETURN NEW;
                END $$
                """);
        jdbc.execute("""
                CREATE TRIGGER log_sync AFTER UPDATE ON mercato_iam.keycloak_sync_tasks
                FOR EACH ROW EXECUTE FUNCTION log_sync()
                """);
    }

    private void requestLogoutOfEveryone() {
        jdbc.update("""
                INSERT INTO mercato_iam.keycloak_sync_tasks AS t
                    (account_id, requested_version, synced_version, logout_requested, unlock_requested,
                     setup_email_requested, attempt_count, next_attempt_at, pending_since, updated_at)
                SELECT account_id, 1, 0, TRUE, FALSE, FALSE, 0, now(), now(), now() FROM mercato_iam.accounts
                ON CONFLICT (account_id) DO UPDATE SET
                    requested_version = t.requested_version + 1,
                    logout_requested = TRUE,
                    attempt_count = 0,
                    next_attempt_at = EXCLUDED.next_attempt_at,
                    pending_since = COALESCE(t.pending_since, EXCLUDED.pending_since),
                    updated_at = EXCLUDED.updated_at
                """);
    }

    private void awaitAllSynced() {
        await().atMost(Duration.ofSeconds(60)).until(() -> jdbc.queryForObject("""
                SELECT count(*) FROM mercato_iam.keycloak_sync_tasks WHERE requested_version > synced_version
                """, Integer.class) == 0);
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
                        "--mercato.security.authorization-source=database",
                        "--mercato.security.buyer.issuer-uri=" + issuer("mercato-buyer"),
                        "--mercato.security.staff.issuer-uri=" + issuer("mercato-staff"),
                        "--mercato.iam.sync.enabled=true",
                        "--mercato.iam.sync.buyer-client-secret=test-only",
                        "--mercato.iam.sync.staff-client-secret=test-only",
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

    private static String issuer(String realm) {
        return "http://localhost:" + KEYCLOAK.getAddress().getPort() + "/realms/" + realm;
    }

    private static HttpServer keycloak() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.setExecutor(EXECUTOR);
            server.createContext("/", exchange -> {
                List<String> path = List.of(exchange.getRequestURI().getPath().split("/"));
                exchange.getRequestBody().readAllBytes();
                byte[] body = "{\"access_token\": \"test-only\", \"enabled\": true}".getBytes(StandardCharsets.UTF_8);
                int users = path.indexOf("users");
                if (users >= 0) {
                    String account = path.get(users + 1);
                    if (!IN_PROGRESS.add(account)) {
                        OVERLAPS.add(account);
                    }
                    if (path.getLast().equals("logout")) {
                        LOGOUTS.computeIfAbsent(account, key -> new AtomicInteger()).incrementAndGet();
                    }
                    try {
                        Thread.sleep(50);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    IN_PROGRESS.remove(account);
                }
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}

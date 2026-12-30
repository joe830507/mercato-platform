package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Pauses its own PostgreSQL container: connections stay open, but nothing answers on them. */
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
                "mercato.security.authorization-source=database"
        }
)
@Import(TestTokens.Decoders.class)
class AuthorizationUnresponsiveDatabaseIntegrationTest {

    private static final Duration RESPONSE_LIMIT = Duration.ofSeconds(10);
    private static final Duration RECOVERY_LIMIT = Duration.ofSeconds(15);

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
    private HikariDataSource dataSource;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ObjectMapper objectMapper;

    private boolean paused;

    @AfterEach
    void unpauseAfterFailure() {
        if (paused) {
            unpause();
        }
    }

    /** The pool checks connections that were idle for over 500 ms, so this fails before the query is sent. */
    @Test
    void idleConnectionsReturn503() throws Exception {
        String token = superAdmin();
        assertThat(TestTokens.get(port, "/api/v1/admin/me", token).statusCode()).isEqualTo(200);
        Thread.sleep(1_000);

        pause();
        assertUnavailable(send("/api/v1/admin/me", token));
        // Several callers at once must not queue behind each other's timeout.
        List<CompletableFuture<HttpResponse<String>>> requests = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            requests.add(send("/api/v1/admin/me", token));
        }
        for (var request : requests) {
            assertUnavailable(request);
        }
        unpause();

        assertRecovers("/api/v1/admin/me", token);
    }

    @Test
    void lookupAlreadySentReturns503() throws Exception {
        String token = superAdmin();
        assertUnavailableWhilePausedOn("mercato_iam.accounts", "ACCESS EXCLUSIVE", "/api/v1/admin/me", token);
    }

    /** Readers pass this lock, so the request stops at the audit entry, the last step of creating the account. */
    @Test
    void buyerAccountCreationReturns503() throws Exception {
        String token = TestTokens.buyer(UUID.randomUUID().toString(), "BUYER");
        assertUnavailableWhilePausedOn("mercato_iam.audit_logs", "EXCLUSIVE", "/api/v1/me", token);
    }

    @Test
    void authorizationLimitDoesNotStayOnPooledConnections() throws Exception {
        assertThat(TestTokens.get(port, "/api/v1/admin/me", superAdmin()).statusCode()).isEqualTo(200);
        assertThat(TestTokens.get(port, "/api/v1/me", TestTokens.buyer(UUID.randomUUID().toString(), "BUYER"))
                .statusCode()).isEqualTo(200);

        List<Connection> connections = new ArrayList<>();
        try {
            for (int i = 0; i < dataSource.getMaximumPoolSize(); i++) {
                Connection connection = dataSource.getConnection();
                connections.add(connection);
                // The pool's own socketTimeout from application.yml
                assertThat(connection.getNetworkTimeout()).isEqualTo(60_000);
            }
        } finally {
            for (Connection connection : connections) {
                connection.close();
            }
        }
    }

    private void assertUnavailableWhilePausedOn(String table, String lockMode, String path, String token)
            throws Exception {
        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            jdbc.execute("LOCK TABLE " + table + " IN " + lockMode + " MODE");
            CompletableFuture<HttpResponse<String>> request = send(path, token);
            awaitBlockedQuery();
            pause();
            try {
                assertUnavailable(request);
            } finally {
                // This transaction needs the database again to end.
                unpause();
            }
        });
        assertRecovers(path, token);
    }

    private void awaitBlockedQuery() {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted", Integer.class) == 0) {
            assertThat(System.nanoTime()).as("no query waits for the lock").isLessThan(deadline);
        }
    }

    private String superAdmin() {
        String staff = UUID.randomUUID().toString();
        new AccountRows(jdbc).create(staff, "STAFF", "ACTIVE", "SUPER_ADMIN");
        return TestTokens.staff(staff, "ADMIN");
    }

    private CompletableFuture<HttpResponse<String>> send(String path, String token) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return TestTokens.get(port, path, token);
            } catch (Exception ex) {
                throw new CompletionException(ex);
            }
        }, task -> Thread.ofVirtual().start(task));
    }

    private void assertUnavailable(CompletableFuture<HttpResponse<String>> request) {
        assertThat(request).succeedsWithin(RESPONSE_LIMIT).satisfies(response -> {
            assertThat(response.statusCode()).isEqualTo(503);
            JsonNode problem = objectMapper.readTree(response.body());
            assertThat(problem.get("code").asString()).isEqualTo("SERVICE_UNAVAILABLE");
            assertThat(problem.get("correlationId").asString())
                    .isEqualTo(response.headers().firstValue("X-Correlation-Id").orElseThrow());
        });
    }

    private void assertRecovers(String path, String token) throws Exception {
        long start = System.nanoTime();
        int status;
        do {
            status = send(path, token).get(RECOVERY_LIMIT.toSeconds(), TimeUnit.SECONDS).statusCode();
        } while (status != 200 && System.nanoTime() - start < RECOVERY_LIMIT.toNanos());
        assertThat(status).isEqualTo(200);
    }

    private void pause() {
        POSTGRES.getDockerClient().pauseContainerCmd(POSTGRES.getContainerId()).exec();
        paused = true;
    }

    private void unpause() {
        POSTGRES.getDockerClient().unpauseContainerCmd(POSTGRES.getContainerId()).exec();
        paused = false;
    }
}

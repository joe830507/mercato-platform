package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.outbox.InProcessEventPublisher;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationInitializer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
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

/**
 * The pool's {@code socketTimeout}, shortened to 6 seconds, which is still clearly longer than the 3 seconds of
 * the authorization lookup. Pauses its own PostgreSQL container: connections stay open, but nothing answers.
 */
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.datasource.hikari.data-source-properties.socketTimeout=6",
                "mercato.outbox.relay-scheduling-enabled=true",
                "mercato.outbox.lease-duration=1s",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.opentelemetry.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + TestTokens.BUYER_ISSUER,
                "mercato.security.staff.issuer-uri=" + TestTokens.STAFF_ISSUER,
                "mercato.security.authorization-source=database"
        }
)
@Import(TestTokens.Decoders.class)
@DirtiesContext // Otherwise the cached context would keep polling the outbox of a stopped database.
class DatabaseSocketTimeoutIntegrationTest {

    private static final Duration SOCKET_TIMEOUT = Duration.ofSeconds(6);
    private static final Duration WAIT_LIMIT = Duration.ofSeconds(20);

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
    private FlywayMigrationInitializer migrations;

    @Autowired
    private OutboxWriter outboxWriter;

    @Autowired
    private InProcessEventPublisher publisher;

    @Autowired
    private Clock clock;

    @Autowired
    private ObjectMapper objectMapper;

    private volatile boolean paused;

    @AfterEach
    void unpauseAfterFailure() {
        if (paused) {
            unpause();
        }
    }

    @Test
    void publicQueryFailsAfterTheSocketTimeout() {
        String path = "/api/v1/search/products";

        TimedResponse response = requestWhilePausedOn("mercato_search.product_index", path, null);

        assertThat(response.status()).isEqualTo(500);
        assertThat(response.code()).isEqualTo("INTERNAL_ERROR");
        assertThat(response.elapsed()).isBetween(SOCKET_TIMEOUT.minusMillis(500), SOCKET_TIMEOUT.plusSeconds(4));
        await("the query works again", () -> get(path, null).statusCode() == 200);
    }

    @Test
    void authorizationKeepsItsShorterLimit() throws Exception {
        String path = "/api/v1/admin/me";
        String staff = UUID.randomUUID().toString();
        new AccountRows(jdbc).create(staff, "STAFF", "ACTIVE", "SUPER_ADMIN");
        String token = TestTokens.staff(staff, "ADMIN");

        TimedResponse response = requestWhilePausedOn("mercato_iam.accounts", path, token);

        assertThat(response.status()).isEqualTo(503);
        assertThat(response.code()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(response.elapsed()).isLessThan(SOCKET_TIMEOUT.minusMillis(500));
        await("the lookup works again", () -> get(path, token).statusCode() == 200);

        // The first login of a buyer uses the shorter limit for a whole transaction.
        assertThat(get("/api/v1/me", TestTokens.buyer(UUID.randomUUID().toString(), "BUYER")).statusCode())
                .isEqualTo(200);
        assertEveryPooledConnectionHasTheSocketTimeout();
    }

    /** Another instance's migration holds the lock for longer than the pool would wait. */
    @Test
    void migrationMayWaitLongerThanTheSocketTimeout() throws Exception {
        CompletableFuture<Void> migration = new TransactionTemplate(transactionManager).execute(transaction -> {
            jdbc.execute("LOCK TABLE mercato_cart.flyway_schema_history IN ACCESS EXCLUSIVE MODE");
            CompletableFuture<Void> running = CompletableFuture.runAsync(() -> {
                try {
                    migrations.afterPropertiesSet();
                } catch (Exception ex) {
                    throw new CompletionException(ex);
                }
            }, task -> Thread.ofVirtual().start(task));
            awaitBlockedQuery();
            sleep(SOCKET_TIMEOUT.plusSeconds(2));
            assertThat(running).isNotDone();
            return running;
        });

        assertThat(migration).succeedsWithin(WAIT_LIMIT);
    }

    @Test
    void outboxRelayDeliversTheEventAgainAfterTheDatabaseRecovers(CapturedOutput output) {
        String topic = "test.socket-timeout.v1";
        AtomicInteger deliveries = new AtomicInteger();
        publisher.subscribe(topic, event -> {
            if (deliveries.incrementAndGet() == 1) {
                pause(); // The next statement of the relay's own thread gets no answer.
            }
        });
        UUID eventId = writeEvent(topic);

        await("the relay gives up while the database is still paused",
                () -> output.getAll().contains("Scheduled outbox relay poll failed"));
        assertThat(paused).isTrue();
        assertThat(deliveries).hasValue(1);
        unpause();

        await("the event is published", () -> "PUBLISHED".equals(jdbc.queryForObject(
                "SELECT status FROM mercato_outbox.outbox_events WHERE event_id = ?", String.class, eventId)));
        assertThat(deliveries).hasValue(2);
    }

    private record TimedResponse(int status, String code, Duration elapsed) {
    }

    /** Sends the request while the table is locked, and pauses the database once the query waits for the lock. */
    private TimedResponse requestWhilePausedOn(String table, String path, String token) {
        return new TransactionTemplate(transactionManager).execute(transaction -> {
            jdbc.execute("LOCK TABLE " + table + " IN ACCESS EXCLUSIVE MODE");
            long start = System.nanoTime();
            CompletableFuture<HttpResponse<String>> request =
                    CompletableFuture.supplyAsync(() -> get(path, token), task -> Thread.ofVirtual().start(task));
            awaitBlockedQuery();
            pause();
            try {
                assertThat(request).succeedsWithin(WAIT_LIMIT);
                Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
                JsonNode problem = objectMapper.readTree(request.join().body());
                return new TimedResponse(request.join().statusCode(), problem.get("code").asString(), elapsed);
            } finally {
                // This transaction needs the database again to end.
                unpause();
            }
        });
    }

    private void assertEveryPooledConnectionHasTheSocketTimeout() throws Exception {
        List<Connection> connections = new ArrayList<>();
        try {
            // The relay may be using one of them.
            for (int i = 0; i < dataSource.getMaximumPoolSize() - 1; i++) {
                Connection connection = dataSource.getConnection();
                connections.add(connection);
                assertThat(connection.getNetworkTimeout()).isEqualTo((int) SOCKET_TIMEOUT.toMillis());
            }
        } finally {
            for (Connection connection : connections) {
                connection.close();
            }
        }
    }

    private UUID writeEvent(String topic) {
        String id = "ord_" + UUID.randomUUID();
        EventEnvelope<Map<String, Object>> envelope = EventEnvelope.<Map<String, Object>>builder()
                .eventId(new UuidV7Generator(clock).generate())
                .eventType("mercato.order.created")
                .source("mercato/ordering")
                .occurredAt(clock.instant())
                .aggregateType("order")
                .aggregateId(id)
                .aggregateVersion(1L)
                .partitionKey(id)
                .idempotencyKey(id + ":v1:created")
                .correlationId("corr-" + id)
                .data(Map.of("orderId", id))
                .build();
        return new TransactionTemplate(transactionManager)
                .execute(transaction -> outboxWriter.write(topic, envelope).eventId());
    }

    private void awaitBlockedQuery() {
        await("a query waits for the lock", () -> jdbc.queryForObject(
                "SELECT count(*) FROM pg_locks WHERE NOT granted", Integer.class) > 0);
    }

    private static void await(String description, BooleanSupplier condition) {
        long deadline = System.nanoTime() + WAIT_LIMIT.toNanos();
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as(description).isLessThan(deadline);
            sleep(Duration.ofMillis(50));
        }
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    private HttpResponse<String> get(String path, String token) {
        try {
            return TestTokens.get(port, path, token);
        } catch (Exception ex) {
            throw new CompletionException(ex);
        }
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

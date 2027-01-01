package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.joe830507.mercato.inventory.api.InventoryCommand;
import io.github.joe830507.mercato.inventory.api.InventoryCommandType;
import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** A Keycloak that accepts connections but never answers must not stop the outbox relay. */
@Tag("keycloak")
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=true",
                "mercato.security.authorization-source=database",
                "mercato.iam.sync.enabled=true",
                "mercato.iam.sync.buyer-client-secret=test-only",
                "mercato.iam.sync.staff-client-secret=test-only",
                "mercato.iam.event-pull.enabled=true",
                "mercato.iam.event-pull.poll-interval=1s",
                "mercato.iam.event-pull.buyer-client-secret=test-only",
                "mercato.iam.event-pull.staff-client-secret=test-only",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.logging.export.otlp.enabled=false"
        }
)
// Stops the worker with the containers; a cached context would keep polling a database that is gone.
@DirtiesContext
class KeycloakSyncIsolationIntegrationTest {

    /** More than the worker has threads. */
    private static final int ACCOUNTS = 10;

    private static final ServerSocket SILENT_KEYCLOAK = silentServer();

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
        String realms = "http://localhost:" + SILENT_KEYCLOAK.getLocalPort() + "/realms/";
        registry.add("mercato.security.buyer.issuer-uri", () -> realms + "mercato-buyer");
        registry.add("mercato.security.staff.issuer-uri", () -> realms + "mercato-staff");
    }

    @Autowired
    private InventoryModuleApi inventory;

    @Autowired
    private OutboxWriter outbox;

    @Autowired
    private UuidV7Generator eventIds;

    @Autowired
    private Clock clock;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MeterRegistry meters;

    @AfterAll
    static void closeServer() throws IOException {
        SILENT_KEYCLOAK.close();
    }

    @Test
    void outboxKeepsPublishingWhileKeycloakHangs() {
        jdbc.sql("""
                INSERT INTO mercato_iam.accounts (account_id, realm_type, status, version, created_at, updated_at)
                SELECT 'buyer-' || n, 'BUYER', 'SUSPENDED', 1, now(), now() FROM generate_series(1, :accounts) n
                """).param("accounts", ACCOUNTS).update();
        jdbc.sql("""
                INSERT INTO mercato_iam.keycloak_sync_tasks
                    (account_id, requested_version, synced_version, logout_requested, unlock_requested,
                     setup_email_requested, attempt_count, next_attempt_at, pending_since, updated_at)
                SELECT account_id, 1, 0, TRUE, FALSE, FALSE, 0, now(), now(), now() FROM mercato_iam.accounts
                """).update();
        await().atMost(Duration.ofSeconds(20)).until(() -> leases("keycloak_sync_tasks") == 4 && leases("keycloak_event_cursors") == 4);

        writeOutboxEvent();

        // Shorter than the five seconds one Keycloak call may take.
        await().atMost(Duration.ofSeconds(4)).until(() -> jdbc
                .sql("SELECT status FROM mercato_outbox.outbox_events WHERE aggregate_id = 'ord_sync'")
                .query(String.class).single().equals("PUBLISHED"));
        await().atMost(Duration.ofSeconds(30)).until(() -> jdbc
                .sql("SELECT count(*) FROM mercato_iam.keycloak_sync_tasks WHERE last_error = 'TIMEOUT token'")
                .query(Integer.class).single() == ACCOUNTS);
        assertThat(meters.get("mercato_iam_keycloak_sync_oldest_pending_seconds").gauge().value()).isPositive();
    }

    private int leases(String table) {
        return jdbc.sql("SELECT count(*) FROM mercato_iam." + table + " WHERE lease_owner IS NOT NULL")
                .query(Integer.class).single();
    }

    private static ServerSocket silentServer() {
        try {
            // Nobody accepts; the operating system completes the connections waiting in the backlog.
            return new ServerSocket(0, 200, InetAddress.getLoopbackAddress());
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    private void writeOutboxEvent() {
        inventory.adjustStock(new StockAdjustment("adj_sync", "sel_self_operated", "sku_sync", 1, "initial stock", "acc_staff", "test"));
        inventory.reserve("chk_sync", Instant.now().plusSeconds(900), List.of(new ReservationLine("sku_sync", 1)));
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> outbox.write(
                InventoryCommandType.TOPIC,
                EventEnvelope.<InventoryCommand>builder()
                        .eventId(eventIds.generate())
                        .eventType(InventoryCommandType.COMMIT.eventType())
                        .schemaVersion(InventoryCommandType.SCHEMA_VERSION)
                        .source("mercato/ordering")
                        .occurredAt(clock.instant())
                        .aggregateType("order")
                        .aggregateId("ord_sync")
                        .checkoutId("chk_sync")
                        .idempotencyKey("ord_sync:v2:commit")
                        .correlationId("test")
                        .data(new InventoryCommand("chk_sync"))
                        .build()));
    }
}

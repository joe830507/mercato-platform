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
import java.time.Instant;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** A stuck purge of expired client info must not stop the outbox relay. */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=true",
                "mercato.iam.audit.client-info-purge-initial-delay=0s",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.logging.export.otlp.enabled=false"
        }
)
class AuditPurgeIsolationIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    /** Runs before the application is ready, so the first purge finds the table locked. */
    @TestConfiguration(proxyBeanMethods = false)
    static class LockedClientInfo {

        private Connection connection;

        @Bean
        ApplicationRunner lockClientInfo(DataSource dataSource) {
            return args -> {
                connection = dataSource.getConnection();
                connection.setAutoCommit(false);
                try (Statement statement = connection.createStatement()) {
                    statement.execute("LOCK TABLE mercato_iam.audit_client_info IN ACCESS EXCLUSIVE MODE");
                }
            };
        }

        void release() throws SQLException {
            connection.rollback();
            connection.close();
        }
    }

    @Autowired
    private LockedClientInfo lockedClientInfo;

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

    @Test
    void outboxKeepsPublishingWhileThePurgeIsStuck() throws Exception {
        try {
            await().atMost(Duration.ofSeconds(20)).until(this::isPurgeWaiting);

            writeOutboxEvent();

            await().atMost(Duration.ofSeconds(20)).until(() -> jdbc
                    .sql("SELECT status FROM mercato_outbox.outbox_events WHERE aggregate_id = 'ord_purge'")
                    .query(String.class).single().equals("PUBLISHED"));
            assertThat(isPurgeWaiting()).as("the purge must still be stuck").isTrue();
        } finally {
            lockedClientInfo.release();
        }
        await().atMost(Duration.ofSeconds(20)).until(() -> !isPurgeWaiting());
    }

    private boolean isPurgeWaiting() {
        return jdbc.sql("""
                SELECT count(*) FROM pg_locks
                WHERE NOT granted AND relation = 'mercato_iam.audit_client_info'::regclass
                """).query(Integer.class).single() > 0;
    }

    private void writeOutboxEvent() {
        inventory.adjustStock(new StockAdjustment("adj_purge", "sel_self_operated", "sku_purge", 1, "initial stock", "acc_staff", "test"));
        inventory.reserve("chk_purge", Instant.now().plusSeconds(900), List.of(new ReservationLine("sku_purge", 1)));
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> outbox.write(
                InventoryCommandType.TOPIC,
                EventEnvelope.<InventoryCommand>builder()
                        .eventId(eventIds.generate())
                        .eventType(InventoryCommandType.COMMIT.eventType())
                        .schemaVersion(InventoryCommandType.SCHEMA_VERSION)
                        .source("mercato/ordering")
                        .occurredAt(clock.instant())
                        .aggregateType("order")
                        .aggregateId("ord_purge")
                        .checkoutId("chk_purge")
                        .idempotencyKey("ord_purge:v2:commit")
                        .correlationId("test")
                        .data(new InventoryCommand("chk_purge"))
                        .build()));
    }
}

package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.joe830507.mercato.inventory.api.InventoryCommand;
import io.github.joe830507.mercato.inventory.api.InventoryCommandType;
import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.inventory.api.ReservationStatus;
import io.github.joe830507.mercato.inventory.api.ReserveResult;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.inventory.api.StockLevel;
import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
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

/**
 * The assembled application supplies what inventory needs: savepoints, relay and subscription.
 *
 * <p>The relay polls in the background, so the context must close before the containers stop.
 * Otherwise the cached context keeps polling a database that is gone until the JVM exits.
 */
@Testcontainers
@DirtiesContext
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=true",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.logging.export.otlp.enabled=false"
        }
)
class InventoryModuleWiringTest {

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    /** Leaves a command waiting in the Outbox before the application is ready, as after a restart. */
    @TestConfiguration(proxyBeanMethods = false)
    static class PendingCommandAtStartup {

        @Bean
        ApplicationRunner pendingCommand(
                InventoryModuleApi inventory,
                OutboxWriter outbox,
                UuidV7Generator eventIds,
                Clock clock,
                PlatformTransactionManager transactionManager
        ) {
            return args -> {
                inventory.adjustStock(
                        new StockAdjustment("adj_startup", "sel_self_operated", "sku_startup", 1, "initial stock", "acc_staff", "test"));
                inventory.reserve("chk_startup", Instant.now().plusSeconds(900), List.of(new ReservationLine("sku_startup", 1)));
                new TransactionTemplate(transactionManager).executeWithoutResult(tx -> outbox.write(
                        InventoryCommandType.TOPIC,
                        EventEnvelope.<InventoryCommand>builder()
                                .eventId(eventIds.generate())
                                .eventType(InventoryCommandType.COMMIT.eventType())
                                .schemaVersion(InventoryCommandType.SCHEMA_VERSION)
                                .source("mercato/ordering")
                                .occurredAt(clock.instant())
                                .aggregateType("order")
                                .aggregateId("ord_startup")
                                .checkoutId("chk_startup")
                                .idempotencyKey("ord_startup:v2:commit")
                                .correlationId("test")
                                .data(new InventoryCommand("chk_startup"))
                                .build()));
            };
        }
    }

    @Autowired
    private InventoryModuleApi inventory;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void refusedReservationDoesNotPoisonTheCallersTransaction() {
        inventory.adjustStock(new StockAdjustment("adj_1", "sel_self_operated", "sku_1", 1, "initial stock", "acc_staff", "test"));

        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            assertThat(inventory.reserve("chk_1", Instant.now().plusSeconds(900), List.of(new ReservationLine("sku_1", 2))).outcome())
                    .isEqualTo(ReserveResult.Outcome.OUT_OF_STOCK);
            assertThat(inventory.reserve("chk_2", Instant.now().plusSeconds(900), List.of(new ReservationLine("sku_1", 1))).outcome())
                    .isEqualTo(ReserveResult.Outcome.RESERVED);
        });

        assertThat(inventory.findStock("sku_1"))
                .get().extracting(StockLevel::skuId, StockLevel::sellerId, StockLevel::availableQty, StockLevel::reservedQty)
                .containsExactly("sku_1", "sel_self_operated", 0, 1);
    }

    /** An alert on the metric needs it to exist before the first rejection. */
    @Test
    void inventoryMetricsAreOnTheApplicationRegistry() {
        assertThat(meterRegistry.get("mercato_inventory_command_rejected_total").counters())
                .hasSize(2)
                .allSatisfy(counter -> assertThat(counter.count()).isZero());
        assertThat(meterRegistry.get("mercato_inventory_adjustments_total").counters()).hasSize(4);
        assertThat(meterRegistry.get("mercato_inventory_lock_timeouts_total").counters()).hasSize(3);
        assertThat(List.of(
                "mercato_inventory_overdue_held_reservations",
                "mercato_inventory_oldest_overdue_held_seconds",
                "mercato_inventory_reconcile_mismatched_skus",
                "mercato_inventory_reconcile_last_success_epoch_seconds"))
                .allSatisfy(name -> assertThat(meterRegistry.find(name).gauge()).as(name).isNotNull());
    }

    @Test
    void commandPendingAtStartupIsDeliveredOnTheFirstAttempt() {
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertThat(jdbc.sql(
                        "SELECT status, retry_count FROM mercato_outbox.outbox_events WHERE aggregate_id = 'ord_startup'")
                .query()
                .singleRow())
                .containsEntry("status", "PUBLISHED")
                .containsEntry("retry_count", 0));

        assertThat(inventory.findReservationStatus("chk_startup")).contains(ReservationStatus.COMMITTED);
        assertThat(inventory.findStock("sku_startup"))
                .get().extracting(StockLevel::skuId, StockLevel::sellerId, StockLevel::availableQty, StockLevel::reservedQty)
                .containsExactly("sku_startup", "sel_self_operated", 0, 0);
    }
}

package io.github.joe830507.mercato.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.joe830507.mercato.inventory.api.AdjustmentOutcome;
import io.github.joe830507.mercato.inventory.api.CommandResult;
import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.inventory.api.ReserveResult;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.inventory.api.StockLevel;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Runs the service against real PostgreSQL and checks the test plan's invariants I1-I3, plus the
 * ledger, over the whole database after every test. Tests use their own SKUs and checkouts.
 */
abstract class InventoryTestBase {

    static final Instant NOW = Instant.parse("2026-01-02T03:04:05.123456Z");
    static final String SELLER = "sel_self_operated";

    // One container for all test classes; Testcontainers removes it when the JVM exits.
    private static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();
    static final HikariDataSource DATA_SOURCE = new HikariDataSource();

    static {
        POSTGRES.start();
        DATA_SOURCE.setJdbcUrl(POSTGRES.getJdbcUrl());
        DATA_SOURCE.setUsername(POSTGRES.getUsername());
        DATA_SOURCE.setPassword(POSTGRES.getPassword());
        DATA_SOURCE.setMaximumPoolSize(32);
        Flyway.configure()
                .dataSource(DATA_SOURCE)
                .schemas("mercato_inventory")
                .locations("classpath:db/migration/inventory")
                .load()
                .migrate();
    }

    static final JdbcTransactionManager TRANSACTIONS = new JdbcTransactionManager(DATA_SOURCE);
    static final JdbcClient JDBC = JdbcClient.create(DATA_SOURCE);

    final InventoryService inventory = new InventoryService(
            new InventoryRepository(JDBC, DSL.using(DATA_SOURCE, SQLDialect.POSTGRES)), TRANSACTIONS, Clock.fixed(NOW, ZoneOffset.UTC));

    @AfterEach
    void invariantsHold() {
        assertThat(JDBC.sql("""
                        SELECT s.sku_id
                          FROM mercato_inventory.stock s
                          LEFT JOIN (
                                SELECT l.sku_id,
                                       COALESCE(SUM(l.quantity) FILTER (WHERE r.status = 'HELD'), 0) AS held,
                                       COALESCE(SUM(l.quantity) FILTER (WHERE r.status = 'COMMITTED'), 0) AS committed
                                  FROM mercato_inventory.reservation_line l
                                  JOIN mercato_inventory.reservation r USING (checkout_id)
                                 GROUP BY l.sku_id
                               ) q ON q.sku_id = s.sku_id
                          LEFT JOIN (
                                SELECT sku_id,
                                       SUM(available_delta) AS available,
                                       SUM(reserved_delta) AS reserved,
                                       COALESCE(SUM(available_delta) FILTER (WHERE movement_type = 'ADJUST'), 0) AS adjusted
                                  FROM mercato_inventory.stock_movement
                                 GROUP BY sku_id
                               ) m ON m.sku_id = s.sku_id
                         WHERE s.available_qty < 0
                            OR s.reserved_qty < 0
                            OR s.reserved_qty <> COALESCE(q.held, 0)
                            OR s.available_qty + s.reserved_qty + COALESCE(q.committed, 0) <> COALESCE(m.adjusted, 0)
                            OR s.available_qty <> COALESCE(m.available, 0)
                            OR s.reserved_qty <> COALESCE(m.reserved, 0)
                        """)
                .query(String.class)
                .list())
                .as("SKUs violating I1 (non-negative), I2 (reserved = HELD), I3 (conservation) or the ledger")
                .isEmpty();
    }

    static String newId(String prefix) {
        return prefix + "_" + UUID.randomUUID();
    }

    /** Creates a SKU whose name sorts by {@code label} within one test. */
    String newSku(String label, int quantity) {
        String skuId = newId("sku_" + label);
        assertThat(adjust(skuId, quantity)).isEqualTo(AdjustmentOutcome.APPLIED);
        return skuId;
    }

    AdjustmentOutcome adjust(String skuId, int delta) {
        return inventory.adjustStock(new StockAdjustment(newId("adj"), SELLER, skuId, delta, "test"));
    }

    static ReservationLine line(String skuId, int quantity) {
        return new ReservationLine(skuId, quantity);
    }

    String reserved(ReservationLine... lines) {
        String checkoutId = newId("chk");
        assertThat(inventory.reserve(checkoutId, List.of(lines)).outcome())
                .isEqualTo(ReserveResult.Outcome.RESERVED);
        return checkoutId;
    }

    void assertStock(String skuId, int available, int reserved) {
        assertThat(inventory.findStock(skuId)).contains(new StockLevel(skuId, SELLER, available, reserved));
    }

    static void assertApplied(CommandResult result) {
        assertThat(result.outcome()).isEqualTo(CommandResult.Outcome.APPLIED);
    }

    static int countRows(String table, String checkoutId) {
        return JDBC.sql("SELECT COUNT(*) FROM mercato_inventory." + table + " WHERE checkout_id = ?")
                .param(checkoutId)
                .query(Integer.class)
                .single();
    }

    /** Releases all tasks at once and returns their results; any exception fails the test. */
    static <T> List<T> runTogether(List<Callable<T>> tasks) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(tasks.size());
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<T>> futures = new ArrayList<>();
            for (Callable<T> task : tasks) {
                futures.add(executor.submit(() -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    return task.call();
                }));
            }
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        }
    }
}

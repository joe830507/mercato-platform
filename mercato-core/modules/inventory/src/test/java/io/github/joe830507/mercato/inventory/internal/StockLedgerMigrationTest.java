package io.github.joe830507.mercato.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** V3 on a database that already has V2 data. Every test uses its own throwaway database. */
class StockLedgerMigrationTest {

    private static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @BeforeAll
    static void start() {
        POSTGRES.start();
    }

    @AfterAll
    static void stop() {
        POSTGRES.stop();
    }

    @Test
    void historyIsBackfilledIncludingNegativeIntermediateQuantities() {
        DataSource database = databaseAtV2();
        JdbcClient jdbc = JdbcClient.create(database);
        // The removal got the lower movement ID although it took effect after the addition.
        history(jdbc, 0, 0);

        migrate(database, "3");

        assertThat(jdbc.sql("""
                        SELECT concat_ws(' ', movement_type, available_before, available_after,
                                         reserved_before, reserved_after, actor_id, correlation_id)
                          FROM mercato_inventory.stock_movement
                         ORDER BY movement_id
                        """)
                .query(String.class)
                .list())
                .containsExactly(
                        "ADJUST 0 -3 0 0 UNKNOWN",
                        "ADJUST -3 2 0 0 UNKNOWN",
                        "RESERVE 2 0 0 2 SYSTEM");
        assertThat(jdbc.sql("""
                        SELECT payment_deadline_at - created_at = INTERVAL '15 minutes'
                          FROM mercato_inventory.reservation
                        """)
                .query(Boolean.class)
                .single()).isTrue();
        assertThatThrownBy(() -> jdbc.sql("UPDATE mercato_inventory.reservation SET payment_deadline_at = NULL")
                .update()).hasMessageContaining("chk_reservation_deadline");
        assertThatThrownBy(() -> insertAfterV3(jdbc, "1, 0, 0, 5", "'valid reason'"))
                .hasMessageContaining("chk_stock_movement_balance");
        assertThatThrownBy(() -> insertAfterV3(jdbc, "0, 0, 0, 0", "NULL"))
                .hasMessageContaining("chk_stock_movement_reason");
        // The previous release's insert lacks the new columns: it must not run against V3.
        assertThatThrownBy(() -> jdbc.sql("""
                        INSERT INTO mercato_inventory.stock_movement
                            (sku_id, seller_id, movement_type, adjustment_id, available_delta, reserved_delta,
                             reason, occurred_at)
                        VALUES ('sku_1', 's', 'ADJUST', 'old', 1, 0, 'old code', now())
                        """).update()).hasMessageContaining("null value");
    }

    @Test
    void ledgerThatDoesNotAddUpStopsTheMigration() {
        DataSource database = databaseAtV2();
        JdbcClient jdbc = JdbcClient.create(database);
        history(jdbc, 3, 0);

        assertThatThrownBy(() -> migrate(database, "3"))
                .hasMessageContaining("does not add up to stock for 1 SKU(s)");
        assertStillAtV2(jdbc);
    }

    @Test
    void stockOverTheLimitStopsTheMigration() {
        DataSource database = databaseAtV2();
        JdbcClient jdbc = JdbcClient.create(database);
        history(jdbc, 0, 10_000_000);

        assertThatThrownBy(() -> migrate(database, "3")).hasMessageContaining("chk_stock_total");
        assertStillAtV2(jdbc);
    }

    private static void history(JdbcClient jdbc, int available, int extraAvailable) {
        jdbc.sql("INSERT INTO mercato_inventory.stock VALUES ('sku_1', 's', ?, 2, now(), now())")
                .param(available + extraAvailable)
                .update();
        jdbc.sql("INSERT INTO mercato_inventory.reservation VALUES ('chk_1', 'HELD', now(), now())").update();
        jdbc.sql("INSERT INTO mercato_inventory.reservation_line VALUES ('chk_1', 'sku_1', 's', 2)").update();
        jdbc.sql("""
                        INSERT INTO mercato_inventory.stock_movement
                            (sku_id, seller_id, movement_type, checkout_id, adjustment_id,
                             available_delta, reserved_delta, reason, occurred_at)
                        VALUES ('sku_1', 's', 'ADJUST', NULL, 'adj_1', -3, 0, 'test', now()),
                               ('sku_1', 's', 'ADJUST', NULL, 'adj_2', 5, 0, 'test', now()),
                               ('sku_1', 's', 'RESERVE', 'chk_1', NULL, -2, 2, NULL, now())
                        """).update();
    }

    /** Quantities are available before and after, then reserved before and after; the deltas are zero. */
    private static void insertAfterV3(JdbcClient jdbc, String quantities, String reason) {
        String[] values = quantities.split(", ");
        jdbc.sql("""
                        INSERT INTO mercato_inventory.stock_movement
                            (sku_id, seller_id, movement_type, adjustment_id, available_delta, reserved_delta,
                             available_before, available_after, reserved_before, reserved_after,
                             reason, actor_id, occurred_at)
                        VALUES ('sku_1', 's', 'ADJUST', 'adj_new', 0, 0, %s, %s, %s, %s, %s, 'a', now())
                        """.formatted(values[0], values[1], values[2], values[3], reason)).update();
    }

    private static void assertStillAtV2(JdbcClient jdbc) {
        assertThat(jdbc.sql("""
                        SELECT count(*) FROM information_schema.columns
                         WHERE table_schema = 'mercato_inventory'
                           AND column_name IN ('payment_deadline_at', 'available_before', 'actor_id')
                        """)
                .query(Integer.class)
                .single()).isZero();
        assertThat(jdbc.sql("SELECT version FROM mercato_inventory.flyway_schema_history WHERE version = '3'")
                .query(String.class)
                .list()).isEqualTo(List.of());
    }

    private static DataSource databaseAtV2() {
        String name = "db_" + UUID.randomUUID().toString().replace("-", "");
        JdbcClient.create(dataSource(POSTGRES.getJdbcUrl())).sql("CREATE DATABASE " + name).update();
        DataSource database = dataSource(
                POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/" + name));
        migrate(database, "2");
        return database;
    }

    private static DataSource dataSource(String url) {
        return new DriverManagerDataSource(url, POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    private static void migrate(DataSource database, String version) {
        Flyway.configure()
                .dataSource(database)
                .schemas("mercato_inventory")
                .locations("classpath:db/migration/inventory")
                .target(version)
                .load()
                .migrate();
    }
}

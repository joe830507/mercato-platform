package io.github.joe830507.mercato.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.zaxxer.hikari.HikariDataSource;
import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Overdue-reservation gauges and reconciliation. Both look at the whole database, and some cases break
 * it on purpose, so every test gets a database of its own.
 */
class InventoryMonitoringTest {

    private static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();
    private static final Instant NOW = Instant.parse("2026-01-02T03:04:05Z");

    private final AtomicReference<Instant> now = new AtomicReference<>(NOW);
    private final Clock clock = ((InstantSource) now::get).withZone(ZoneOffset.UTC);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();

    private HikariDataSource dataSource;
    private JdbcClient jdbc;
    private InventoryRepository repository;
    private InventoryService inventory;

    @BeforeAll
    static void startDatabase() {
        POSTGRES.start();
    }

    @AfterAll
    static void stopDatabase() {
        POSTGRES.stop();
    }

    @BeforeEach
    void createDatabase() {
        String database = "monitoring_" + UUID.randomUUID().toString().replace("-", "");
        try (HikariDataSource admin = dataSource(POSTGRES.getJdbcUrl())) {
            JdbcClient.create(admin).sql("CREATE DATABASE " + database).update();
        }
        dataSource = dataSource(POSTGRES.getJdbcUrl()
                .replace("/" + POSTGRES.getDatabaseName(), "/" + database));
        Flyway.configure()
                .dataSource(dataSource)
                .schemas("mercato_inventory")
                .locations("classpath:db/migration/inventory")
                .load()
                .migrate();
        jdbc = JdbcClient.create(dataSource);
        repository = new InventoryRepository(
                jdbc, DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES));
        inventory = new InventoryService(repository, new JdbcTransactionManager(dataSource), clock,
                new InventoryMetrics(metrics, 1_000), new InventoryLimits(50, 99));
    }

    @AfterEach
    void closeDatabase() {
        dataSource.close();
    }

    @Test
    void overdueGaugesCountHeldReservationsPastTheirDeadline() {
        OverdueReservationMetrics overdue = overdueMetrics(Duration.ofSeconds(30));
        assertThat(gauge(OverdueReservationMetrics.COUNT_METRIC_NAME)).isNaN();
        assertThat(gauge(OverdueReservationMetrics.OLDEST_METRIC_NAME)).isNaN();

        stock("sku_a", 10);
        reserve("chk_old", NOW.minusSeconds(400));
        reserve("chk_new", NOW.minusSeconds(100));
        reserve("chk_due_now", NOW);
        reserve("chk_paid", NOW.minusSeconds(900));
        inventory.commit("chk_paid");
        overdue.sample();

        assertThat(gauge(OverdueReservationMetrics.COUNT_METRIC_NAME)).isEqualTo(2);
        assertThat(gauge(OverdueReservationMetrics.OLDEST_METRIC_NAME)).isEqualTo(400);

        inventory.release("chk_old");
        inventory.release("chk_new");
        overdue.sample();

        assertThat(gauge(OverdueReservationMetrics.COUNT_METRIC_NAME)).isZero();
        assertThat(gauge(OverdueReservationMetrics.OLDEST_METRIC_NAME)).isZero();
        overdue.destroy();
    }

    @Test
    void overdueGaugesReadNoDataRatherThanAnOldValue() {
        OverdueReservationMetrics overdue = overdueMetrics(Duration.ofSeconds(30));
        overdue.sample();
        now.set(NOW.plusSeconds(90));
        assertThat(gauge(OverdueReservationMetrics.COUNT_METRIC_NAME)).isZero();

        dataSource.close();
        assertThatThrownBy(overdue::sample).isInstanceOf(RuntimeException.class);
        now.set(NOW.plusSeconds(90).plusMillis(1));

        assertThat(gauge(OverdueReservationMetrics.COUNT_METRIC_NAME)).isNaN();
        assertThat(gauge(OverdueReservationMetrics.OLDEST_METRIC_NAME)).isNaN();
        overdue.destroy();
    }

    @Test
    void overdueGaugesSampleByThemselvesOnceStarted() {
        OverdueReservationMetrics overdue = overdueMetrics(Duration.ofMillis(10));

        overdue.start();

        await().untilAsserted(() -> assertThat(gauge(OverdueReservationMetrics.COUNT_METRIC_NAME)).isZero());
        overdue.destroy();
    }

    @Test
    void consistentStockReconcilesWithoutMismatch() {
        StockReconciliationJob job = job(Duration.ofDays(1), "0 0 3 * * *");
        assertThat(gauge(StockReconciliationJob.MISMATCHED_METRIC_NAME)).isZero();
        assertThat(gauge(StockReconciliationJob.LAST_SUCCESS_METRIC_NAME)).isZero();
        stock("sku_a", 5);
        reserve("chk_held", NOW.plusSeconds(900));
        reserve("chk_paid", NOW.plusSeconds(900));
        inventory.commit("chk_paid");

        List<ILoggingEvent> errors = errorsLoggedDuring(job::reconcile);

        assertThat(errors).isEmpty();
        assertThat(gauge(StockReconciliationJob.MISMATCHED_METRIC_NAME)).isZero();
        assertThat(gauge(StockReconciliationJob.LAST_SUCCESS_METRIC_NAME)).isEqualTo(NOW.getEpochSecond());
    }

    @Test
    void everyKindOfMismatchIsReportedPerSkuAndNothingIsRepaired() {
        StockReconciliationJob job = job(Duration.ofDays(1), "0 0 3 * * *");
        stock("sku_edited", 5);
        stock("sku_held", 5);
        stock("sku_chain", 5);
        stock("sku_ok", 5);
        inventory.reserve("chk_held", NOW.plusSeconds(900), List.of(new ReservationLine("sku_held", 2)));
        jdbc.sql("UPDATE mercato_inventory.stock SET available_qty = 99 WHERE sku_id = 'sku_edited'").update();
        // Stock and ledger still agree; only the HELD lines no longer do.
        jdbc.sql("UPDATE mercato_inventory.reservation SET status = 'RELEASED' WHERE checkout_id = 'chk_held'")
                .update();
        // Two movements that cancel out: the sums still match, but they do not continue from each other.
        jdbc.sql("""
                INSERT INTO mercato_inventory.stock_movement
                    (sku_id, seller_id, movement_type, adjustment_id, reason, actor_id, correlation_id,
                     available_delta, reserved_delta, available_before, available_after,
                     reserved_before, reserved_after, occurred_at)
                SELECT 'sku_chain', 'sel', 'ADJUST', 'adj_broken_' || delta, 'broken by test', 'test', 'test',
                       delta, 0, 50, 50 + delta, 0, 0, now()
                  FROM (VALUES (1), (-1)) AS d(delta)
                """).update();

        List<ILoggingEvent> errors = errorsLoggedDuring(job::reconcile);

        assertThat(gauge(StockReconciliationJob.MISMATCHED_METRIC_NAME)).isEqualTo(3);
        assertThat(errors).extracting(ILoggingEvent::getFormattedMessage).hasSize(4)
                .anySatisfy(line -> assertThat(line)
                        .contains("sku_id=sku_edited", "available_qty=99", "ledger_available=5"))
                .anySatisfy(line -> assertThat(line)
                        .contains("sku_id=sku_held", "reserved_qty=2", "ledger_reserved=2", "held=null"))
                .anySatisfy(line -> assertThat(line)
                        .contains("sku_id=sku_chain", "available_before=50", "previous_available=5"));
        assertThat(jdbc.sql("SELECT available_qty FROM mercato_inventory.stock WHERE sku_id = 'sku_edited'")
                .query(Integer.class).single()).isEqualTo(99);
    }

    @Test
    void onlyOneHundredSkusAreLogged() {
        StockReconciliationJob job = job(Duration.ofDays(1), "0 0 3 * * *");
        jdbc.sql("""
                INSERT INTO mercato_inventory.stock
                    (sku_id, seller_id, available_qty, reserved_qty, created_at, updated_at)
                SELECT 'sku_' || n, 'sel', 1, 0, now(), now() FROM generate_series(1, 101) AS n
                """).update();

        List<ILoggingEvent> errors = errorsLoggedDuring(job::reconcile);

        assertThat(gauge(StockReconciliationJob.MISMATCHED_METRIC_NAME)).isEqualTo(101);
        assertThat(errors).hasSize(101);
        assertThat(errors.getFirst().getFormattedMessage()).contains("skus=101", "logged=100");
    }

    @Test
    void failedReconciliationKeepsTheLastResult() {
        StockReconciliationJob job = job(Duration.ofDays(1), "0 0 3 * * *");
        job.reconcile();
        dataSource.close();
        now.set(NOW.plusSeconds(60));

        assertThatThrownBy(job::reconcile).isInstanceOf(DataAccessException.class);

        assertThat(gauge(StockReconciliationJob.LAST_SUCCESS_METRIC_NAME)).isEqualTo(NOW.getEpochSecond());
    }

    @Test
    void reconciliationRunsShortlyAfterStartup() {
        StockReconciliationJob job = job(Duration.ofMillis(10), "0 0 3 * * *");

        job.start();

        await().untilAsserted(() -> assertThat(gauge(StockReconciliationJob.LAST_SUCCESS_METRIC_NAME))
                .isEqualTo(NOW.getEpochSecond()));
        job.destroy();
    }

    @Test
    void reconciliationRunsOnItsSchedule() {
        StockReconciliationJob job = job(Duration.ofDays(1), "* * * * * *");

        job.start();

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(
                gauge(StockReconciliationJob.LAST_SUCCESS_METRIC_NAME)).isEqualTo(NOW.getEpochSecond()));
        job.destroy();
    }

    private OverdueReservationMetrics overdueMetrics(Duration interval) {
        return new OverdueReservationMetrics(repository, clock, metrics, interval);
    }

    private StockReconciliationJob job(Duration initialDelay, String cron) {
        return new StockReconciliationJob(
                repository, clock, metrics, initialDelay, cron, ZoneId.of("Asia/Taipei"));
    }

    private void stock(String skuId, int quantity) {
        inventory.adjustStock(new StockAdjustment(
                "adj_" + skuId, "sel", skuId, quantity, "test stock", "acc_staff", "test"));
    }

    private void reserve(String checkoutId, Instant deadline) {
        inventory.reserve(checkoutId, deadline, List.of(new ReservationLine("sku_a", 1)));
    }

    private double gauge(String name) {
        return metrics.get(name).gauge().value();
    }

    private static HikariDataSource dataSource(String url) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(url);
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        return dataSource;
    }

    private static List<ILoggingEvent> errorsLoggedDuring(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(StockReconciliationJob.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list.stream().filter(event -> event.getLevel() == Level.ERROR).toList();
    }
}

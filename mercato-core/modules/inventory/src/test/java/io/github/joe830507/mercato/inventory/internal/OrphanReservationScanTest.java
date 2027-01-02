package io.github.joe830507.mercato.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.zaxxer.hikari.HikariDataSource;
import io.github.joe830507.mercato.inventory.api.CheckoutOrderLookup;
import io.github.joe830507.mercato.inventory.api.CheckoutOrderState;
import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.inventory.api.ReservationStatus;
import io.github.joe830507.mercato.inventory.api.ReserveResult;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.inventory.api.StockLevel;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.flywaydb.core.Flyway;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Test plan INV-QA-07 with a stand-in for {@code ordering}. The scan looks at the whole database, so
 * every test gets a database of its own.
 */
class OrphanReservationScanTest {

    private static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();
    private static final Instant CREATED = Instant.parse("2026-01-02T03:04:05Z");
    private static final Duration MILLI = Duration.ofMillis(1);
    private static final String SKU = "sku_orphan";
    private static final int STOCK = 500;

    private final AtomicReference<Instant> now = new AtomicReference<>(CREATED);
    private final Clock clock = ((InstantSource) now::get).withZone(ZoneOffset.UTC);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final InventoryMetrics inventoryMetrics = new InventoryMetrics(metrics, 1000);
    private final List<List<String>> lookups = new ArrayList<>();
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private final Logger jobLogger = (Logger) LoggerFactory.getLogger(OrphanReservationScanJob.class);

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
        String database = "orphan_" + UUID.randomUUID().toString().replace("-", "");
        JdbcClient.create(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                        POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()))
                .sql("CREATE DATABASE " + database)
                .update();
        dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/" + database));
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        Flyway.configure()
                .dataSource(dataSource)
                .schemas("mercato_inventory")
                .locations("classpath:db/migration/inventory")
                .load()
                .migrate();
        jdbc = JdbcClient.create(dataSource);
        repository = new InventoryRepository(
                jdbc, DSL.using(new TransactionAwareDataSourceProxy(dataSource), SQLDialect.POSTGRES));
        inventory = new InventoryService(
                repository, new JdbcTransactionManager(dataSource), clock, inventoryMetrics, new InventoryLimits(50, 99));
        inventory.adjustStock(
                new StockAdjustment("adj_1", "sel_self_operated", SKU, STOCK, "test stock", "acc_staff", "test"));
        logs.start();
        jobLogger.addAppender(logs);
    }

    @AfterEach
    void stockStillAddsUp() {
        jobLogger.detachAppender(logs);
        try {
            assertThat(repository.findStockMismatches()).isEmpty();
            assertThat(repository.findLedgerBreaks()).isEmpty();
        } finally {
            dataSource.close();
        }
    }

    /** One of the two conditions alone is not enough, and neither is reached a millisecond early. */
    @ParameterizedTest(name = "deadline after {0}, scanned after {1}{2} ms: settled={3}")
    @CsvSource({
            // Old enough, not overdue enough
            "PT20M, PT46M, 0, false",
            // Overdue enough, not old enough
            "PT5M, PT40M, 0, false",
            // The age decides
            "PT5M, PT45M, -1, false",
            "PT5M, PT45M, 0, false",
            "PT5M, PT45M, 1, true",
            // The deadline decides
            "PT20M, PT50M, -1, false",
            "PT20M, PT50M, 0, false",
            "PT20M, PT50M, 1, true"
    })
    void scansOnlyWhatIsBothOldAndLongOverdue(Duration deadline, Duration age, int offsetMillis, boolean settled) {
        reserve("chk_1", deadline);
        now.set(CREATED.plus(age).plus(MILLI.multipliedBy(offsetMillis)));

        job(answering(CheckoutOrderState.EXPIRED)).scan();

        assertThat(status("chk_1")).isEqualTo(settled ? ReservationStatus.RELEASED : ReservationStatus.HELD);
        assertThat(lookups).hasSize(settled ? 1 : 0);
    }

    @ParameterizedTest
    @CsvSource({
            "PAID,            COMMITTED,           0, committed",
            "CANCELLING,      CANCELLED_RESTOCKED, 1, cancelled",
            "CANCELLED,       CANCELLED_RESTOCKED, 1, cancelled",
            "EXPIRED,         RELEASED,            1, released",
            "NOT_FOUND,       RELEASED,            1, released",
            "PENDING_PAYMENT, HELD,                0, skipped_pending"
    })
    void settlesByTheStateOfTheOrder(
            CheckoutOrderState state, ReservationStatus expected, int returned, String result) {
        reserve("chk_1", Duration.ofMinutes(15));
        due();

        job(answering(state)).scan();

        assertThat(status("chk_1")).isEqualTo(expected);
        int reserved = expected == ReservationStatus.HELD ? 1 : 0;
        assertThat(inventory.findStock(SKU).orElseThrow())
                .extracting(StockLevel::availableQty, StockLevel::reservedQty)
                .containsExactly(STOCK - 1 + returned, reserved);
        assertCounts(Map.of(result, 1));
        assertThat(warnings()).hasSize(state == CheckoutOrderState.PENDING_PAYMENT ? 1 : 0);
    }

    @ParameterizedTest
    @ValueSource(strings = {"throws", "returns null", "omits it", "maps it to null"})
    void aFailedLookupNeverReleasesStock(String failure) {
        reserve("chk_1", Duration.ofMinutes(15));
        due();

        job(ids -> switch (failure) {
            case "throws" -> throw new IllegalStateException("ordering is down");
            case "returns null" -> null;
            case "omits it" -> Map.of();
            default -> java.util.Collections.singletonMap("chk_1", null);
        }).scan();

        assertThat(status("chk_1")).isEqualTo(ReservationStatus.HELD);
        assertCounts(Map.of("lookup_failed", 1));
        assertThat(warnings()).singleElement().asString().contains("chk_1");
    }

    /** All share one deadline, so the page boundary falls between checkout IDs. */
    @ParameterizedTest
    @ValueSource(strings = {"awaiting payment", "unlisted", "lookup failed"})
    void aFullPageOfSkippedReservationsDoesNotHoldBackTheNext(String reason) {
        for (int i = 0; i <= OrphanReservationScanJob.BATCH_SIZE; i++) {
            reserve("chk_%03d".formatted(i), Duration.ofMinutes(15));
        }
        due();

        job(ids -> {
            if (ids.contains("chk_100")) {
                return Map.of("chk_100", CheckoutOrderState.EXPIRED);
            }
            if (reason.equals("lookup failed")) {
                throw new IllegalStateException("ordering is down");
            }
            return reason.equals("unlisted") ? Map.of() : all(ids, CheckoutOrderState.PENDING_PAYMENT);
        }).scan();

        assertThat(lookups).extracting(List::size).containsExactly(100, 1);
        assertThat(status("chk_100")).isEqualTo(ReservationStatus.RELEASED);
        assertThat(status("chk_099")).isEqualTo(ReservationStatus.HELD);
        assertCounts(Map.of(
                reason.equals("awaiting payment") ? "skipped_pending" : "lookup_failed", 100,
                "released", 1));
    }

    @Test
    void holdsNeitherTransactionNorLockWhileAskingOrdering() {
        reserve("chk_1", Duration.ofMinutes(15));
        due();

        job(ids -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            // Would fail at once if the scan had the row locked.
            jdbc.sql("SELECT checkout_id FROM mercato_inventory.reservation FOR UPDATE NOWAIT")
                    .query(String.class)
                    .list();
            return all(ids, CheckoutOrderState.EXPIRED);
        }).scan();

        assertThat(status("chk_1")).isEqualTo(ReservationStatus.RELEASED);
    }

    /** Payment arrives between the answer and the release. */
    @Test
    void anAnswerOutdatedByReacquireChangesNothing() {
        reserve("chk_1", Duration.ofMinutes(15));
        due();

        job(ids -> {
            inventory.reacquire("chk_1");
            return all(ids, CheckoutOrderState.EXPIRED);
        }).scan();

        assertThat(status("chk_1")).isEqualTo(ReservationStatus.COMMITTED);
        assertCounts(Map.of());
    }

    @Test
    void oneFailureDoesNotStopTheRest() throws SQLException {
        reserve("chk_1", Duration.ofMinutes(15));
        reserve("chk_2", Duration.ofMinutes(15));
        due();
        OrphanReservationScanJob job = job(answering(CheckoutOrderState.EXPIRED));

        try (Connection other = dataSource.getConnection(); Statement statement = other.createStatement()) {
            other.setAutoCommit(false);
            statement.execute(
                    "SELECT 1 FROM mercato_inventory.reservation WHERE checkout_id = 'chk_1' FOR UPDATE");
            job.scan();
            other.rollback();
        }

        assertThat(status("chk_1")).isEqualTo(ReservationStatus.HELD);
        assertThat(status("chk_2")).isEqualTo(ReservationStatus.RELEASED);
        assertCounts(Map.of("released", 1));
        assertThat(warnings()).singleElement().asString().contains("chk_1");

        job.scan();

        assertThat(status("chk_1")).isEqualTo(ReservationStatus.RELEASED);
        assertCounts(Map.of("released", 2));
    }

    @Test
    void instancesScanningTogetherSettleEachReservationOnce() throws Exception {
        for (int i = 0; i < 20; i++) {
            reserve("chk_%03d".formatted(i), Duration.ofMinutes(15));
        }
        due();
        // Both instances have read the same page before either changes anything.
        CyclicBarrier bothAsked = new CyclicBarrier(2);
        CheckoutOrderLookup lookup = ids -> {
            try {
                bothAsked.await(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return all(ids, CheckoutOrderState.EXPIRED);
        };

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            List<Future<?>> scans = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                scans.add(executor.submit(job(lookup)::scan));
            }
            for (Future<?> scan : scans) {
                scan.get(60, TimeUnit.SECONDS);
            }
        }

        assertThat(inventory.findStock(SKU).orElseThrow())
                .extracting(StockLevel::availableQty, StockLevel::reservedQty)
                .containsExactly(STOCK, 0);
        assertCounts(Map.of("released", 20));
    }

    @Test
    void runsOnItsOwnThreadOnceStarted() {
        reserve("chk_1", Duration.ofMinutes(15));
        due();
        AtomicReference<String> thread = new AtomicReference<>();
        OrphanReservationScanJob job = job(ids -> {
            thread.set(Thread.currentThread().getName());
            return all(ids, CheckoutOrderState.EXPIRED);
        }, Duration.ofMillis(100));

        job.start();
        try {
            await().atMost(Duration.ofSeconds(20)).untilAsserted(
                    () -> assertThat(status("chk_1")).isEqualTo(ReservationStatus.RELEASED));
        } finally {
            job.destroy();
        }

        assertThat(thread.get()).startsWith("inventory-orphan-scan-");
    }

    private OrphanReservationScanJob job(CheckoutOrderLookup lookup) {
        return job(lookup, Duration.ofMinutes(5));
    }

    private OrphanReservationScanJob job(CheckoutOrderLookup lookup, Duration interval) {
        CheckoutOrderLookup recording = ids -> {
            synchronized (lookups) {
                lookups.add(List.copyOf(ids));
            }
            return lookup.findStates(ids);
        };
        return new OrphanReservationScanJob(recording, repository, inventory, inventoryMetrics, clock, interval);
    }

    private static CheckoutOrderLookup answering(CheckoutOrderState state) {
        return ids -> all(ids, state);
    }

    private static Map<String, CheckoutOrderState> all(Collection<String> ids, CheckoutOrderState state) {
        return ids.stream().collect(Collectors.toMap(Function.identity(), id -> state));
    }

    /** Reserves one piece at {@code CREATED}, with the deadline that long afterwards. */
    private void reserve(String checkoutId, Duration deadline) {
        assertThat(inventory.reserve(checkoutId, CREATED.plus(deadline), List.of(new ReservationLine(SKU, 1)))
                .outcome()).isEqualTo(ReserveResult.Outcome.RESERVED);
    }

    /** Late enough for a reservation with the default 15 minutes to pay. */
    private void due() {
        now.set(CREATED.plus(Duration.ofHours(1)));
    }

    private ReservationStatus status(String checkoutId) {
        return inventory.findReservationStatus(checkoutId).orElseThrow();
    }

    /** Every result is registered; those not named must be zero. */
    private void assertCounts(Map<String, Integer> expected) {
        for (String result : List.of("committed", "released", "cancelled", "skipped_pending", "lookup_failed")) {
            assertThat(metrics.get("mercato_inventory_orphan_scan_total").tag("result", result).counter().count())
                    .as(result)
                    .isEqualTo(expected.getOrDefault(result, 0).doubleValue());
        }
    }

    private List<String> warnings() {
        return logs.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }
}

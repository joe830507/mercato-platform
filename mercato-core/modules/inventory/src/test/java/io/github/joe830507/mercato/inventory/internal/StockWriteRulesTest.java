package io.github.joe830507.mercato.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.inventory.api.AdjustmentOutcome;
import io.github.joe830507.mercato.inventory.api.CommandResult;
import io.github.joe830507.mercato.inventory.api.ReservationStatus;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.inventory.internal.jooq.tables.records.StockMovementRecord;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionTemplate;

/** The ledger columns, the quantity limits, the adjustment rules and the bounds on waiting. */
class StockWriteRulesTest extends InventoryTestBase {

    @Test
    void everyMovementRecordsQuantitiesActorAndCorrelationId() {
        String sku = newSku("a", 10);
        String checkoutId = reserved(line(sku, 3));
        inventory.commit(checkoutId);

        assertThat(JDBC.sql("""
                        SELECT movement_type, available_before, available_after, reserved_before, reserved_after,
                               actor_id
                          FROM mercato_inventory.stock_movement
                         WHERE sku_id = ?
                         ORDER BY movement_id
                        """)
                .param(sku)
                .query()
                .listOfRows())
                .extracting(row -> List.copyOf(row.values()))
                .containsExactly(
                        List.of("ADJUST", 0, 10, 0, 0, ACTOR),
                        List.of("RESERVE", 10, 7, 0, 3, "SYSTEM"),
                        List.of("COMMIT", 7, 7, 3, 0, "SYSTEM"));
        assertThat(JDBC.sql("""
                        SELECT count(*) FROM mercato_inventory.stock_movement
                         WHERE sku_id = ? AND coalesce(correlation_id, '') = ''
                        """)
                .param(sku)
                .query(Integer.class)
                .single()).isZero();
        assertThat(JDBC.sql("SELECT payment_deadline_at FROM mercato_inventory.reservation WHERE checkout_id = ?")
                .param(checkoutId)
                .query((rs, row) -> rs.getTimestamp(1).toInstant())
                .single()).isEqualTo(DEADLINE);
    }

    @Test
    void replayReturnsTheFirstResultIgnoringWhoAsksAndSurroundingSpace() {
        String sku = newSku("a", 10);
        String key = newId("adj");
        StockMovementRecord first = inventory.adjust(
                new StockAdjustment(key, SELLER, sku, -4, "  damaged goods ", ACTOR, "req_1")).movement().orElseThrow();
        adjust(sku, 1);

        InventoryService.AdjustmentResult replay = inventory.adjust(
                new StockAdjustment(key, SELLER, sku, -4, "damaged goods", "acc_other", "req_2"));

        assertThat(replay.outcome()).isEqualTo(AdjustmentOutcome.ALREADY_APPLIED);
        assertThat(replay.movement()).contains(first);
        assertThat(first.getReason()).isEqualTo("damaged goods");
        assertThat(first.getAvailableBefore()).isEqualTo(10);
        assertThat(first.getAvailableAfter()).isEqualTo(6);
        assertThat(inventory.adjust(new StockAdjustment(key, SELLER, sku, -4, "another reason", ACTOR, "req_3"))
                .outcome()).isEqualTo(AdjustmentOutcome.ID_REUSED);
        assertStock(sku, 7, 0);
    }

    @Test
    void oneKeyUsedForTwoSkusAtOnceTakesEffectOnce() throws Exception {
        String key = newId("adj");
        String a = newId("sku_a");
        String b = newId("sku_b");

        List<AdjustmentOutcome> outcomes = runTogether(java.util.stream.IntStream.range(0, 40)
                .<java.util.concurrent.Callable<AdjustmentOutcome>>mapToObj(i -> () -> inventory.adjustStock(
                        new StockAdjustment(key, SELLER, i % 2 == 0 ? a : b, 5, "initial stock", ACTOR, "test")))
                .toList());

        assertThat(outcomes).filteredOn(AdjustmentOutcome.APPLIED::equals).hasSize(1);
        assertThat(outcomes).filteredOn(AdjustmentOutcome.ALREADY_APPLIED::equals).hasSize(19);
        assertThat(outcomes).filteredOn(AdjustmentOutcome.ID_REUSED::equals).hasSize(20);
        // The refused SKU was not even left as an empty stock row.
        assertThat(List.of(inventory.findStock(a), inventory.findStock(b))).filteredOn(java.util.Optional::isPresent)
                .hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 100_001, -100_001, Integer.MAX_VALUE, Integer.MIN_VALUE})
    void deltaOutOfRangeIsRejected(int delta) {
        assertThatThrownBy(() -> new StockAdjustment("adj", SELLER, "sku", delta, "valid reason", ACTOR, "test"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void reasonIsCountedInCharactersAfterStripping() {
        for (String reason : new String[] {"abcd", "   abcd   ", "x".repeat(501), "abc\u0007def", "ab\ncdef"}) {
            assertThatThrownBy(() -> new StockAdjustment("adj", SELLER, "sku", 1, reason, ACTOR, "test"))
                    .as(reason)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        String sku = newId("sku");
        // 500 characters outside the BMP are 1000 Java chars, and fit the column.
        for (String reason : new String[] {"abcde", "\uD83D\uDCE6".repeat(500)}) {
            assertThat(inventory.adjustStock(
                    new StockAdjustment(newId("adj"), SELLER, sku, 100_000, reason, ACTOR, "test")))
                    .isEqualTo(AdjustmentOutcome.APPLIED);
        }
    }

    @Test
    void totalStockStopsAtTheLimit() {
        String sku = newSkuAtLimit(2);
        reserved(line(sku, 5));

        assertThat(adjust(sku, 3)).isEqualTo(AdjustmentOutcome.STOCK_LIMIT_EXCEEDED);
        assertThat(adjust(sku, 2)).isEqualTo(AdjustmentOutcome.APPLIED);
        assertThat(adjust(sku, 1)).isEqualTo(AdjustmentOutcome.STOCK_LIMIT_EXCEEDED);
        assertStock(sku, 9_999_995, 5);
        for (String quantities : new String[] {"10000001, 0", "2147483647, 2147483647"}) {
            assertThatThrownBy(() -> JDBC.sql("""
                    INSERT INTO mercato_inventory.stock VALUES ('sku_over', 's', %s, now(), now())
                    """.formatted(quantities)).update()).hasMessageContaining("chk_stock_total");
        }
    }

    @Test
    void restockOverTheLimitChangesNothing() {
        String other = newSku("a", 5);
        String sku = newSku("b", 5);
        String checkoutId = reserved(line(other, 1), line(sku, 5));
        inventory.commit(checkoutId);
        fill(sku, 9_999_998);

        assertThat(inventory.cancelRestock(checkoutId)).isEqualTo(
                new CommandResult(CommandResult.Outcome.STOCK_LIMIT_EXCEEDED, ReservationStatus.COMMITTED));
        assertStock(other, 4, 0);
        assertStock(sku, 9_999_998, 0);

        adjust(sku, -10);
        assertApplied(inventory.cancelRestock(checkoutId));
        assertStock(sku, 9_999_993, 0);
    }

    @Test
    void quantityPerLineIsLimitedAndDeadlineRequired() {
        String sku = newSku("a", 200);

        assertThatThrownBy(() -> inventory.reserve(newId("chk"), DEADLINE, List.of(line(sku, 100))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inventory.reserve(newId("chk"), null, List.of(line(sku, 1))))
                .isInstanceOf(IllegalArgumentException.class);
        reserved(line(sku, 99));
        assertStock(sku, 101, 99);
    }

    @Test
    void statusUpdateRequiresTheExpectedStatus() {
        String sku = newSku("a", 5);
        String checkoutId = reserved(line(sku, 1));

        assertThatThrownBy(() -> repository().updateReservationStatus(
                checkoutId, ReservationStatus.RELEASED, ReservationStatus.COMMITTED, NOW))
                .isInstanceOf(IllegalStateException.class);
        assertThat(inventory.findReservationStatus(checkoutId)).contains(ReservationStatus.HELD);
    }

    @Test
    void ledgerCannotBeChangedOrEmptied() {
        newSku("a", 1);
        for (String sql : new String[] {
            "UPDATE mercato_inventory.stock_movement SET actor_id = 'x'",
            "DELETE FROM mercato_inventory.stock_movement",
            "TRUNCATE mercato_inventory.stock_movement",
            "TRUNCATE mercato_inventory.stock CASCADE"
        }) {
            assertThatThrownBy(() -> JDBC.sql(sql).update()).as(sql).hasMessageContaining("append-only");
        }
        assertThat(JDBC.sql("""
                        SELECT tgenabled::text FROM pg_trigger
                         WHERE tgrelid = 'mercato_inventory.stock_movement'::regclass AND NOT tgisinternal
                        """)
                .query(String.class)
                .list()).containsExactly("O", "O");
    }

    @Test
    void waitingForALockGivesUpAfterThreeSeconds() throws Exception {
        String sku = newSku("a", 5);
        String checkoutId = reserved(line(sku, 1));
        String key = newId("adj");
        StockAdjustment adjustment = new StockAdjustment(key, SELLER, sku, 1, "initial stock", ACTOR, "test");

        try (Connection blocker = lockedStock(sku)) {
            long start = System.nanoTime();
            assertThatThrownBy(() -> inventory.adjustStock(adjustment)).hasStackTraceContaining("lock timeout");
            assertThatThrownBy(() -> inventory.reserve(newId("chk"), DEADLINE, List.of(line(sku, 1))))
                    .hasStackTraceContaining("lock timeout");
            assertThatThrownBy(() -> inventory.commit(checkoutId)).hasStackTraceContaining("lock timeout");
            assertThat(Duration.ofNanos(System.nanoTime() - start))
                    .isBetween(Duration.ofSeconds(9), Duration.ofSeconds(20));
            blocker.rollback();
        }
        for (String operation : List.of("adjust", "reserve", "command")) {
            assertThat(metrics.get(InventoryMetrics.LOCK_TIMEOUTS_METRIC_NAME)
                    .tag("operation", operation).counter().count()).as(operation).isEqualTo(1);
        }
        // Nothing was written, so the same key still works.
        assertThat(inventory.adjustStock(adjustment)).isEqualTo(AdjustmentOutcome.APPLIED);
        assertStock(sku, 5, 1);
    }

    @Test
    void waitsAreBoundedInsideACallersTransactionToo() {
        new TransactionTemplate(TRANSACTIONS).executeWithoutResult(tx -> {
            newSku("a", 1);
            assertThat(List.of("lock_timeout", "statement_timeout", "transaction_timeout"))
                    .extracting(name -> JDBC.sql("SELECT current_setting(?)").param(name).query(String.class).single())
                    .containsExactly("3s", "5s", "10s");
        });
    }

    /** Each lock wait stays under its own limit; only the transaction as a whole takes too long. */
    @Test
    void slowLocksOneAfterAnotherEndTheWholeTransaction() throws Exception {
        List<String> skus = java.util.stream.IntStream.range(0, 5).mapToObj(i -> newSku("s" + i, 1)).toList();
        String checkoutId = newId("chk");
        List<Connection> blockers = new java.util.ArrayList<>();
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            for (String sku : skus) {
                blockers.add(lockedStock(sku));
            }
            Future<?> reservation = executor.submit(() -> inventory.reserve(
                    checkoutId, DEADLINE, skus.stream().map(sku -> line(sku, 1)).toList()));
            for (Connection blocker : blockers) {
                Thread.sleep(2_500);
                blocker.rollback();
            }
            assertThatThrownBy(() -> reservation.get(30, TimeUnit.SECONDS))
                    .hasStackTraceContaining("transaction timeout");
        } finally {
            for (Connection blocker : blockers) {
                blocker.close();
            }
        }
        assertThat(inventory.findReservationStatus(checkoutId)).isEmpty();
        skus.forEach(sku -> assertStock(sku, 1, 0));
    }

    private static Connection lockedStock(String skuId) throws SQLException {
        Connection connection = DATA_SOURCE.getConnection();
        connection.setAutoCommit(false);
        try (PreparedStatement lock = connection.prepareStatement(
                "SELECT 1 FROM mercato_inventory.stock WHERE sku_id = ? FOR UPDATE")) {
            lock.setString(1, skuId);
            lock.execute();
        }
        return connection;
    }

    private String newSkuAtLimit(int room) {
        String sku = newSku("full", 1);
        fill(sku, 10_000_000 - room);
        return sku;
    }
}

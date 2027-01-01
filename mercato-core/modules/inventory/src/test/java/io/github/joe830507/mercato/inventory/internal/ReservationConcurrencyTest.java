package io.github.joe830507.mercato.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.github.joe830507.mercato.inventory.api.CommandResult;
import io.github.joe830507.mercato.inventory.api.ReservationStatus;
import io.github.joe830507.mercato.inventory.api.ReserveResult;
import io.github.joe830507.mercato.inventory.api.ReserveResult.Outcome;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;

class ReservationConcurrencyTest extends InventoryTestBase {

    /** Scenario 1, at the service layer because there is no checkout API yet. */
    @RepeatedTest(5)
    void oneThousandBuyersCompeteForTheLastItem() throws Exception {
        String sku = newSku("last", 1);

        List<Outcome> outcomes = runTogether(IntStream.range(0, 1_000)
                .<Callable<Outcome>>mapToObj(i -> () ->
                        inventory.reserve(newId("chk"), DEADLINE, List.of(line(sku, 1))).outcome())
                .toList());

        assertThat(Collections.frequency(outcomes, Outcome.RESERVED)).isEqualTo(1);
        assertThat(Collections.frequency(outcomes, Outcome.OUT_OF_STOCK)).isEqualTo(999);
        assertStock(sku, 0, 1);
    }

    /** Scenario 4: opposite request orders, both when stock suffices and when only one can win. */
    @Test
    void oppositeLineOrdersNeverDeadlock() throws Exception {
        for (int round = 0; round < 100; round++) {
            int stock = 1 + round % 2;
            String a = newSku("a", stock);
            String b = newSku("b", stock);

            List<Outcome> outcomes = runTogether(List.of(
                    () -> inventory.reserve(newId("chk"), DEADLINE, List.of(line(a, 1), line(b, 1))).outcome(),
                    () -> inventory.reserve(newId("chk"), DEADLINE, List.of(line(b, 1), line(a, 1))).outcome()));

            assertThat(Collections.frequency(outcomes, Outcome.RESERVED)).isEqualTo(stock);
            assertStock(a, 0, stock);
            assertStock(b, 0, stock);
        }
    }

    /** Forces the dangerous interleaving instead of hoping for it: both must queue on the first SKU. */
    @Test
    void bothLineOrdersWaitOnTheSameSkuWhileHoldingNothingElse() throws Exception {
        String a = newSku("a", 2);
        String b = newSku("b", 2);

        try (Connection blocker = DATA_SOURCE.getConnection();
                ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            blocker.setAutoCommit(false);
            lockStock(blocker, a, "");
            int blockerPid = backendPid(blocker);

            Future<ReserveResult> forward = executor.submit(() ->
                    inventory.reserve(newId("chk"), DEADLINE, List.of(line(a, 1), line(b, 1))));
            Future<ReserveResult> backward = executor.submit(() ->
                    inventory.reserve(newId("chk"), DEADLINE, List.of(line(b, 1), line(a, 1))));
            try {
                await().atMost(Duration.ofSeconds(20)).until(() -> waitingBehind(blockerPid) == 2);
                // NOWAIT fails if either reservation already locked B.
                lockStock(blocker, b, " NOWAIT");
            } finally {
                blocker.rollback();
            }

            assertThat(forward.get(20, TimeUnit.SECONDS).outcome()).isEqualTo(Outcome.RESERVED);
            assertThat(backward.get(20, TimeUnit.SECONDS).outcome()).isEqualTo(Outcome.RESERVED);
        }
        assertStock(a, 0, 2);
        assertStock(b, 0, 2);
    }

    /** Buyers of both last items: each loser must see both as short, never only the first. */
    @RepeatedTest(5)
    void everyLoserOfTheLastItemsSeesAllShortSkus() throws Exception {
        String a = newSku("a", 1);
        String b = newSku("b", 10_000);
        String c = newSku("c", 1);

        List<ReserveResult> results = runTogether(IntStream.range(0, 200)
                .<Callable<ReserveResult>>mapToObj(i -> () -> inventory.reserve(newId("chk"), DEADLINE, i % 2 == 0
                        ? List.of(line(a, 1), line(b, 1), line(c, 1))
                        : List.of(line(c, 1), line(b, 1), line(a, 1))))
                .toList());

        assertThat(Collections.frequency(results, ReserveResult.of(Outcome.RESERVED))).isEqualTo(1);
        assertThat(Collections.frequency(results, ReserveResult.outOfStock(List.of(a, c)))).isEqualTo(199);
        assertStock(a, 0, 1);
        assertStock(b, 9_999, 1);
        assertStock(c, 0, 1);
    }

    /** A refused checkout briefly takes stock before rolling back; that must not cost others a sale. */
    @Test
    void refusedCheckoutsNeverMakeAvailableStockLookShort() throws Exception {
        String scarce = newSku("a", 1);
        String alsoScarce = newSku("c", 1);
        for (int round = 0; round < 50; round++) {
            String wanted = newSku("b", 1);

            List<Callable<ReserveResult>> tasks = new ArrayList<>(Collections.nCopies(10,
                    () -> inventory.reserve(newId("chk"), DEADLINE,
                            List.of(line(alsoScarce, 2), line(wanted, 1), line(scarce, 2)))));
            tasks.add(() -> inventory.reserve(newId("chk"), DEADLINE, List.of(line(wanted, 1))));
            List<ReserveResult> results = runTogether(tasks);

            assertThat(results.getLast()).isEqualTo(ReserveResult.of(Outcome.RESERVED));
            assertThat(results.subList(0, 10)).allSatisfy(result ->
                    assertThat(result.unavailableSkuIds()).contains(scarce, alsoScarce));
            assertStock(wanted, 0, 1);
        }
    }

    /** INV-QA-03: restocking and releasing while shortages are being collected. */
    @Test
    void restockingDuringTheAttemptStillGivesAConsistentAnswer() throws Exception {
        for (int round = 0; round < 100; round++) {
            String a = newSku("a", 1);
            String b = newSku("b", 1);
            String c = newSku("c", 1);
            String holder = reserved(line(b, 1));

            List<Object> results = runTogether(List.<Callable<Object>>of(
                    () -> inventory.reserve(newId("chk"), DEADLINE, List.of(line(c, 2), line(b, 1), line(a, 2))),
                    () -> adjust(a, 1),
                    () -> inventory.release(holder)));

            // C is never restocked, so the attempt always fails and always names C.
            ReserveResult result = (ReserveResult) results.getFirst();
            assertThat(result.outcome()).isEqualTo(Outcome.OUT_OF_STOCK);
            assertThat(result.unavailableSkuIds()).contains(c).isSubsetOf(a, b, c);
            assertStock(a, 2, 0);
            assertStock(b, 1, 0);
            assertStock(c, 1, 0);
        }
    }

    @Test
    void resubmittedCheckoutReservesOnce() throws Exception {
        String sku = newSku("retry", 100);
        String checkoutId = newId("chk");

        List<Outcome> outcomes = runTogether(Collections.nCopies(20,
                () -> inventory.reserve(checkoutId, DEADLINE, List.of(line(sku, 3))).outcome()));

        assertThat(Collections.frequency(outcomes, Outcome.RESERVED)).isEqualTo(1);
        assertThat(Collections.frequency(outcomes, Outcome.ALREADY_RESERVED)).isEqualTo(19);
        assertStock(sku, 97, 3);
    }

    /** Scenario A, inventory part: duplicated Commit and CancelRestock arriving together. */
    @Test
    void concurrentCommitAndCancelRestockAlwaysEndRestocked() throws Exception {
        String a = newSku("a", 5);
        String b = newSku("b", 5);
        for (int round = 0; round < 100; round++) {
            String checkoutId = reserved(line(b, 2), line(a, 1));

            runTogether(List.of(
                    () -> inventory.commit(checkoutId),
                    () -> inventory.cancelRestock(checkoutId),
                    () -> inventory.commit(checkoutId),
                    () -> inventory.cancelRestock(checkoutId)));

            assertThat(inventory.findReservationStatus(checkoutId))
                    .contains(ReservationStatus.CANCELLED_RESTOCKED);
            assertStock(a, 5, 0);
            assertStock(b, 5, 0);
        }
    }

    @Test
    void concurrentReserveAndCancelRestockNeverLeakStock() throws Exception {
        String sku = newSku("tombstone", 1);
        for (int round = 0; round < 100; round++) {
            String checkoutId = newId("chk");

            runTogether(List.<Callable<Object>>of(
                    () -> inventory.reserve(checkoutId, DEADLINE, List.of(line(sku, 1))),
                    () -> inventory.cancelRestock(checkoutId)));

            assertThat(inventory.findReservationStatus(checkoutId))
                    .contains(ReservationStatus.CANCELLED_RESTOCKED);
            assertStock(sku, 1, 0);
        }
    }

    /** Overlapping checkouts in every operation at once; a deadlock would surface as an exception. */
    @RepeatedTest(5)
    void mixedCommandsOnOverlappingSkusStayConsistent() throws Exception {
        List<String> skus = IntStream.range(0, 5).mapToObj(i -> newSku("mix" + i, 40)).toList();

        List<Callable<CommandResult>> tasks = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            Random random = new Random(i);
            List<String> shuffled = new ArrayList<>(skus);
            Collections.shuffle(shuffled, random);
            int lineCount = 2 + random.nextInt(3);
            tasks.add(() -> {
                String checkoutId = newId("chk");
                inventory.reserve(checkoutId, DEADLINE, shuffled.subList(0, lineCount).stream()
                        .map(sku -> line(sku, 1))
                        .toList());
                switch (random.nextInt(4)) {
                    case 0 -> inventory.commit(checkoutId);
                    case 1 -> inventory.release(checkoutId);
                    case 2 -> {
                        inventory.release(checkoutId);
                        inventory.reacquire(checkoutId);
                    }
                    default -> { } // stays HELD
                }
                return random.nextBoolean() ? inventory.cancelRestock(checkoutId) : null;
            });
        }

        assertThat(runTogether(tasks)).hasSize(100);
    }

    private static void lockStock(Connection connection, String skuId, String option) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM mercato_inventory.stock WHERE sku_id = ? FOR UPDATE" + option)) {
            statement.setString(1, skuId);
            statement.executeQuery().close();
        }
    }

    private static int backendPid(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT pg_backend_pid()")) {
            rows.next();
            return rows.getInt(1);
        }
    }

    /** Sessions blocked by the given one, directly or through another waiter. */
    private static int waitingBehind(int pid) {
        return JDBC.sql("""
                        WITH RECURSIVE blocked AS (
                            SELECT pid FROM pg_stat_activity WHERE :pid = ANY (pg_blocking_pids(pid))
                            UNION
                            SELECT a.pid FROM pg_stat_activity a JOIN blocked b ON b.pid = ANY (pg_blocking_pids(a.pid))
                        )
                        SELECT COUNT(*) FROM blocked
                        """)
                .param("pid", pid)
                .query(Integer.class)
                .single();
    }
}

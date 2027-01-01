package io.github.joe830507.mercato.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.inventory.api.ReserveResult;
import io.github.joe830507.mercato.inventory.api.ReserveResult.Outcome;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.transaction.support.TransactionTemplate;

class ReservationTest extends InventoryTestBase {

    /** Scenario 4: the short SKU is first, middle or last in lock order. */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void oneShortLineLeavesNothingReserved(int shortIndex) {
        List<String> skus = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            skus.add(newSku("s" + i, i == shortIndex ? 1 : 10));
        }
        String checkoutId = newId("chk");
        var lines = skus.stream().map(sku -> line(sku, 2)).toList();

        assertThat(inventory.reserve(checkoutId, DEADLINE, lines))
                .isEqualTo(ReserveResult.outOfStock(List.of(skus.get(shortIndex))));

        for (int i = 0; i < 3; i++) {
            assertStock(skus.get(i), i == shortIndex ? 1 : 10, 0);
        }
        assertThat(inventory.findReservationStatus(checkoutId)).isEmpty();
        assertThat(countRows("reservation_line", checkoutId)).isZero();
        assertThat(countRows("stock_movement", checkoutId)).isZero();

        adjust(skus.get(shortIndex), 1);
        assertThat(inventory.reserve(checkoutId, DEADLINE, lines).outcome()).isEqualTo(Outcome.RESERVED);
    }

    @Test
    void skuWithoutStockRecordIsOutOfStock() {
        String known = newSku("a", 1);
        String unknown = newId("sku_z");

        assertThat(inventory.reserve(newId("chk"), DEADLINE, List.of(line(known, 1), line(unknown, 1))))
                .isEqualTo(ReserveResult.outOfStock(List.of(unknown)));
        assertStock(known, 1, 0);
    }

    /** Every non-empty set of short SKUs among five, one of which has no stock record when short. */
    @Test
    void everyShortSkuIsReportedWhateverItsPosition() {
        for (int shortSet = 1; shortSet < 32; shortSet++) {
            List<String> skus = new ArrayList<>();
            List<String> shortSkus = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                boolean isShort = (shortSet >> i & 1) == 1;
                String sku = isShort && i == 2 ? newId("sku_s2") : newSku("s" + i, isShort ? 1 : 10);
                skus.add(sku);
                if (isShort) {
                    shortSkus.add(sku);
                }
            }
            String checkoutId = newId("chk");
            List<ReservationLine> lines = new ArrayList<>(skus.stream().map(sku -> line(sku, 2)).toList());
            Collections.shuffle(lines, new Random(shortSet));

            assertThat(inventory.reserve(checkoutId, DEADLINE, lines)).isEqualTo(ReserveResult.outOfStock(shortSkus));

            for (int i = 0; i < skus.size(); i++) {
                String sku = skus.get(i);
                if (i == 2 && shortSkus.contains(sku)) {
                    assertThat(inventory.findStock(sku)).isEmpty();
                } else {
                    assertStock(sku, shortSkus.contains(sku) ? 1 : 10, 0);
                }
            }
            assertThat(inventory.findReservationStatus(checkoutId)).isEmpty();
            assertThat(countRows("reservation_line", checkoutId)).isZero();
            assertThat(countRows("stock_movement", checkoutId)).isZero();
        }
    }

    @Test
    void outOfStockInsideCallerTransactionKeepsTheCallersOwnWork() {
        String plenty = newSku("a", 10);
        String scarce = newSku("b", 1);
        String committedCheckout = reserved(line(plenty, 1));
        String refusedCheckout = newId("chk");

        new TransactionTemplate(TRANSACTIONS).executeWithoutResult(tx -> {
            inventory.commit(committedCheckout);
            assertThat(inventory.reserve(refusedCheckout, DEADLINE, List.of(line(plenty, 2), line(scarce, 2))).outcome())
                    .isEqualTo(Outcome.OUT_OF_STOCK);
        });

        assertStock(plenty, 9, 0);
        assertStock(scarce, 1, 0);
        assertThat(inventory.findReservationStatus(refusedCheckout)).isEmpty();
    }

    @Test
    void callerRollbackUndoesTheReservation() {
        String sku = newSku("a", 1);
        String checkoutId = newId("chk");

        new TransactionTemplate(TRANSACTIONS).executeWithoutResult(tx -> {
            assertThat(inventory.reserve(checkoutId, DEADLINE, List.of(line(sku, 1))).outcome()).isEqualTo(Outcome.RESERVED);
            tx.setRollbackOnly();
        });

        assertStock(sku, 1, 0);
        assertThat(inventory.findReservationStatus(checkoutId)).isEmpty();
    }

    @Test
    void sameLinesInAnotherOrderAreAReplay() {
        String a = newSku("a", 5);
        String b = newSku("b", 5);
        String checkoutId = reserved(line(a, 1), line(b, 2));

        assertThat(inventory.reserve(checkoutId, DEADLINE, List.of(line(b, 2), line(a, 1))).outcome())
                .isEqualTo(Outcome.ALREADY_RESERVED);
        inventory.commit(checkoutId);
        assertThat(inventory.reserve(checkoutId, DEADLINE, List.of(line(b, 2), line(a, 1))).outcome())
                .isEqualTo(Outcome.ALREADY_RESERVED);
        assertStock(a, 4, 0);
        assertStock(b, 3, 0);
    }

    @Test
    void differentLinesForTheSameCheckoutAreRefused() {
        String sku = newSku("a", 5);
        String checkoutId = reserved(line(sku, 1));

        assertThat(inventory.reserve(checkoutId, DEADLINE, List.of(line(sku, 2))).outcome())
                .isEqualTo(Outcome.LINES_MISMATCH);
        assertStock(sku, 4, 1);
    }

    @Test
    void invalidRequestsAreRejectedBeforeTouchingStock() {
        String sku = newSku("a", 5);

        assertThatThrownBy(() -> inventory.reserve(newId("chk"), DEADLINE, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inventory.reserve(newId("chk"), DEADLINE, List.of(line(sku, 1), line(sku, 1))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> inventory.reserve(" ", DEADLINE, List.of(line(sku, 1))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> line(sku, 0)).isInstanceOf(IllegalArgumentException.class);
        assertStock(sku, 5, 0);
    }

    @Test
    void everyTimestampComesFromTheInjectedClock() {
        String sku = newSku("a", 5);
        String checkoutId = reserved(line(sku, 1));
        inventory.commit(checkoutId);

        assertThat(JDBC.sql("""
                        SELECT created_at FROM mercato_inventory.stock WHERE sku_id = :sku
                        UNION SELECT updated_at FROM mercato_inventory.stock WHERE sku_id = :sku
                        UNION SELECT created_at FROM mercato_inventory.reservation WHERE checkout_id = :checkout
                        UNION SELECT updated_at FROM mercato_inventory.reservation WHERE checkout_id = :checkout
                        UNION SELECT occurred_at FROM mercato_inventory.stock_movement WHERE sku_id = :sku
                        """)
                .param("sku", sku)
                .param("checkout", checkoutId)
                .query(Timestamp.class)
                .list())
                .extracting(Timestamp::toInstant)
                .containsExactly(NOW);
    }
}

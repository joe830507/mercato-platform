package io.github.joe830507.mercato.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

class InStockQueryTest extends InventoryTestBase {

    @Test
    void returnsOnlySkusWithAvailableStock() {
        String inStock = newSku("a", 1);
        String soldOut = newSku("b", 1);
        adjust(soldOut, -1);
        String allReserved = newSku("c", 2);
        reserved(line(allReserved, 2));
        String unknown = newId("sku_unknown");

        assertThat(inventory.findInStockSkuIds(List.of(inStock, soldOut, allReserved, unknown, inStock)))
                .containsExactly(inStock);
        assertThat(inventory.findInStockSkuIds(List.of())).isEmpty();
    }

    /** A search page can hold 100 products with 100 SKUs each. */
    @Test
    void takesAWholeSearchPageOfSkus() {
        String inStock = newSku("a", 1);
        List<String> skuIds = new ArrayList<>(List.of(inStock));
        for (int i = 1; i < 10_000; i++) {
            skuIds.add("sku_missing_" + i);
        }

        assertThat(inventory.findInStockSkuIds(skuIds)).containsExactly(inStock);
    }

    @Test
    void doesNotWaitForAStockRowLock() {
        String skuId = newSku("a", 1);

        new TransactionTemplate(TRANSACTIONS).executeWithoutResult(tx -> {
            reserved(line(skuId, 1));
            try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
                // Another connection sees the last committed quantity, without waiting for this transaction.
                assertThat(executor.submit(() -> inventory.findInStockSkuIds(List.of(skuId)))
                        .get(10, TimeUnit.SECONDS)).isEqualTo(Set.of(skuId));
            } catch (Exception ex) {
                throw new AssertionError(ex);
            }
            tx.setRollbackOnly();
        });
    }
}

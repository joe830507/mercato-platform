package io.github.joe830507.mercato.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.inventory.api.AdjustmentOutcome;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

class StockAdjustmentTest extends InventoryTestBase {

    @Test
    void duplicatedAdjustmentAppliesOnce() throws Exception {
        String sku = newId("sku");
        StockAdjustment adjustment = new StockAdjustment(newId("adj"), SELLER, sku, 7, "initial stock", ACTOR, "test");

        List<AdjustmentOutcome> outcomes =
                runTogether(Collections.nCopies(20, () -> inventory.adjustStock(adjustment)));

        assertThat(Collections.frequency(outcomes, AdjustmentOutcome.APPLIED)).isEqualTo(1);
        assertThat(Collections.frequency(outcomes, AdjustmentOutcome.ALREADY_APPLIED)).isEqualTo(19);
        assertStock(sku, 7, 0);
    }

    @Test
    void cannotRemoveReservedStock() {
        String sku = newSku("a", 5);
        reserved(line(sku, 3));

        assertThat(adjust(sku, -3)).isEqualTo(AdjustmentOutcome.INSUFFICIENT_STOCK);
        assertStock(sku, 2, 3);
        assertThat(adjust(sku, -2)).isEqualTo(AdjustmentOutcome.APPLIED);
        assertStock(sku, 0, 3);
    }

    @Test
    void refusedFirstAdjustmentDoesNotCreateTheSku() {
        String sku = newId("sku");

        assertThat(adjust(sku, -1)).isEqualTo(AdjustmentOutcome.INSUFFICIENT_STOCK);
        assertThat(inventory.findStock(sku)).isEmpty();
    }

    @Test
    void reusedIdAndForeignSellerAreRefused() {
        String sku = newId("sku");
        String adjustmentId = newId("adj");
        inventory.adjustStock(new StockAdjustment(adjustmentId, SELLER, sku, 5, "initial stock", ACTOR, "test"));

        assertThat(inventory.adjustStock(new StockAdjustment(adjustmentId, SELLER, sku, 6, "initial stock", ACTOR, "test")))
                .isEqualTo(AdjustmentOutcome.ID_REUSED);
        assertThat(inventory.adjustStock(new StockAdjustment(newId("adj"), "sel_other", sku, 1, "stolen goods", ACTOR, "test")))
                .isEqualTo(AdjustmentOutcome.SELLER_MISMATCH);
        assertStock(sku, 5, 0);
    }
}

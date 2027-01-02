package io.github.joe830507.mercato.inventory.internal;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.inventory.api.AdjustmentOutcome;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Meter;
import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

class InventoryMetricsTest extends InventoryTestBase {

    @Test
    void everyCounterStartsAtZeroWithoutHighCardinalityTags() {
        assertThat(metrics.getMeters())
                .allSatisfy(meter -> assertThat(((Counter) meter).count()).isZero())
                .extracting(Meter::getId)
                .extracting(id -> id.getName() + id.getTags().stream()
                        .map(tag -> " " + tag.getKey() + "=" + tag.getValue())
                        .reduce("", String::concat))
                .containsExactlyInAnyOrder(
                        "mercato_inventory_adjustments_total direction=in size=normal",
                        "mercato_inventory_adjustments_total direction=in size=large",
                        "mercato_inventory_adjustments_total direction=out size=normal",
                        "mercato_inventory_adjustments_total direction=out size=large",
                        "mercato_inventory_command_rejected_total outcome=rejected",
                        "mercato_inventory_command_rejected_total outcome=not_found",
                        "mercato_inventory_lock_timeouts_total operation=reserve",
                        "mercato_inventory_lock_timeouts_total operation=command",
                        "mercato_inventory_lock_timeouts_total operation=adjust",
                        "mercato_inventory_orphan_scan_total result=committed",
                        "mercato_inventory_orphan_scan_total result=released",
                        "mercato_inventory_orphan_scan_total result=cancelled",
                        "mercato_inventory_orphan_scan_total result=skipped_pending",
                        "mercato_inventory_orphan_scan_total result=lookup_failed");
    }

    @Test
    void adjustmentsAreCountedByDirectionAndSizeOncePerEffect() {
        String sku = newId("sku");
        StockAdjustment first = new StockAdjustment(newId("adj"), SELLER, sku, 1_000, "test stock", ACTOR, "test");

        assertThat(inventory.adjustStock(first)).isEqualTo(AdjustmentOutcome.APPLIED);
        assertThat(inventory.adjustStock(first)).isEqualTo(AdjustmentOutcome.ALREADY_APPLIED);
        assertThat(adjust(sku, 999)).isEqualTo(AdjustmentOutcome.APPLIED);
        assertThat(adjust(sku, -1_000)).isEqualTo(AdjustmentOutcome.APPLIED);
        assertThat(adjust(sku, -1)).isEqualTo(AdjustmentOutcome.APPLIED);
        assertThat(adjust(sku, -5_000)).isEqualTo(AdjustmentOutcome.INSUFFICIENT_STOCK);

        assertThat(adjustments("in", "large")).isEqualTo(1);
        assertThat(adjustments("in", "normal")).isEqualTo(1);
        assertThat(adjustments("out", "large")).isEqualTo(1);
        assertThat(adjustments("out", "normal")).isEqualTo(1);
    }

    @Test
    void nothingIsCountedUntilTheCallersTransactionCommits() {
        TransactionTemplate caller = new TransactionTemplate(TRANSACTIONS);
        caller.executeWithoutResult(tx -> {
            newSku("a", 1);
            inventoryMetrics.commandRejected(false);
            assertThat(adjustments("in", "normal")).isZero();
            tx.setRollbackOnly();
        });
        assertThat(adjustments("in", "normal")).isZero();
        assertThat(rejected("rejected")).isZero();

        caller.executeWithoutResult(tx -> {
            newSku("b", 1);
            inventoryMetrics.commandRejected(true);
        });
        assertThat(adjustments("in", "normal")).isEqualTo(1);
        assertThat(rejected("not_found")).isEqualTo(1);
    }

    @Test
    void onlyALockTimeoutCountsAsOne() {
        inventoryMetrics.countLockTimeout(InventoryMetrics.Operation.RESERVE,
                new IllegalStateException(new SQLException("canceling statement due to statement timeout", "57014")));

        assertThat(metrics.get(InventoryMetrics.LOCK_TIMEOUTS_METRIC_NAME)
                .tag("operation", "reserve").counter().count()).isZero();
    }

    private double adjustments(String direction, String size) {
        return metrics.get(InventoryMetrics.ADJUSTMENTS_METRIC_NAME)
                .tags("direction", direction, "size", size).counter().count();
    }

    private double rejected(String outcome) {
        return metrics.get(InventoryMetrics.REJECTED_METRIC_NAME).tag("outcome", outcome).counter().count();
    }
}

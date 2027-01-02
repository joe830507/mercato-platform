package io.github.joe830507.mercato.inventory.api;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Public API of the inventory module. All commands are idempotent.
 *
 * <p>Every command joins the caller's transaction when there is one (so a stock change can commit
 * together with an Inbox record) and otherwise runs in its own. Business refusals are returned as
 * outcomes, never thrown, and leave no partial change behind: inside a caller's transaction only
 * the inventory work is undone, so the caller may still commit its own work.
 *
 * <p>Row locks taken here are held until the surrounding transaction ends. Call at most one
 * inventory command per transaction, and never wait for external systems after it.
 */
public interface InventoryModuleApi {

    /**
     * Holds all lines for a checkout, or none of them. On
     * {@link ReserveResult.Outcome#OUT_OF_STOCK} the result lists every short SKU, and nothing is
     * recorded, so the same checkout may try again.
     *
     * @param paymentDeadlineAt when payment is due; only monitoring uses it, inventory never releases
     *     because of it, and a repeated call keeps the first value
     * @throws IllegalArgumentException if the deadline is missing, or {@code lines} is empty, repeats
     *     a SKU or exceeds either shared purchase limit (default 50 SKUs and 99 of each)
     */
    ReserveResult reserve(String checkoutId, Instant paymentDeadlineAt, List<ReservationLine> lines);

    /** Payment succeeded while stock was still held: {@code HELD -> COMMITTED}. */
    CommandResult commit(String checkoutId);

    /**
     * Unpaid order expired or was cancelled: {@code HELD -> RELEASED}. If the checkout is unknown it
     * is closed, so a reservation arriving later cannot leak stock.
     */
    CommandResult release(String checkoutId);

    /**
     * Paid order was cancelled: any state {@code -> CANCELLED_RESTOCKED}, returning whatever the
     * checkout still occupies. Final: every later command for the checkout is a no-op or refused.
     */
    CommandResult cancelRestock(String checkoutId);

    /**
     * Payment confirmed within the grace period after the order expired. Takes released stock again,
     * all lines or none, and goes straight to {@code COMMITTED} so that a late {@code Release}
     * cannot free it. If that {@code Release} has not arrived yet, the original hold is committed.
     */
    CommandResult reacquire(String checkoutId);

    /**
     * Adds or removes available stock, creating the SKU on its first adjustment. For tests and sample
     * data only: it checks no permission and writes no audit log.
     */
    AdjustmentOutcome adjustStock(StockAdjustment adjustment);

    Optional<StockLevel> findStock(String skuId);

    /**
     * Stock levels in SKU ID order. SKUs without stock records are omitted and count as zero.
     * Takes no locks, so the answer is for display only. Only {@code reserve} can decide a sale.
     */
    List<StockLevel> findStocks(Collection<String> skuIds);

    /**
     * Returns those of {@code skuIds} that have available stock; unknown SKUs have none. Takes no locks, so the
     * answer is for display only. Never decide a sale on it; only {@code reserve} can do that.
     */
    Set<String> findInStockSkuIds(Collection<String> skuIds);

    Optional<ReservationStatus> findReservationStatus(String checkoutId);
}

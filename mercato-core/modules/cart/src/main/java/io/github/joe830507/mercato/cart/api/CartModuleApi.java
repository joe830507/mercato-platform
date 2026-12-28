package io.github.joe830507.mercato.cart.api;

import java.util.List;

/**
 * Public API of the cart module (authenticated buyers only; guest cart is deferred to P1).
 *
 * <p>Mutations lock the buyer's cart row for the duration of their transaction so concurrent
 * operations for the same buyer serialize without lost updates or deadlocks. Reads do not lock
 * the cart or reserve inventory, and report live price/stock/availability drift against the
 * snapshot captured on the most recent {@link #addItem(String, String, int)}.
 */
public interface CartModuleApi {

    /** Returns the buyer's current cart view enriched with live catalog and inventory checks. */
    CartView getCart(String buyerId);

    /**
     * Adds {@code quantity} of {@code skuId} to the buyer's cart, merging with any existing line
     * and refreshing the price baseline to the SKU's current catalog price.
     */
    CartView addItem(String buyerId, String skuId, int quantity);

    /**
     * Sets the exact {@code quantity} for an existing line without changing its price baseline.
     * Throws {@code ResourceNotFoundException} when the SKU is not in the buyer's cart, and
     * {@link CartLimitExceededException} when increasing a line of a cart above the SKU limit.
     */
    CartView updateItemQuantity(String buyerId, String skuId, int quantity);

    /** Removes {@code skuId} from the buyer's cart if present (idempotent). */
    CartView removeItem(String buyerId, String skuId);

    /** Removes all items from the buyer's cart if present (idempotent). */
    CartView clearCart(String buyerId);

    /**
     * Deducts checked-out quantities from the buyer's cart (N4: deducts by quantity only, clamped
     * at 0, leaving newly added SKUs and excess quantities intact). Joins the caller's transaction
     * when present so order-event consumers can commit deduction and Inbox records atomically.
     *
     * @throws IllegalArgumentException if {@code buyerId} is blank or {@code lines} contains
     *     malformed or duplicate SKUs or non-positive quantities
     */
    void deductItems(String buyerId, List<CartDeductionLine> lines);
}

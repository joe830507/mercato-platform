package io.github.joe830507.mercato.inventory.api;

import java.util.List;

/**
 * Result of a reservation attempt.
 *
 * @param unavailableSkuIds every SKU this attempt found short, sorted by SKU; empty unless the
 *     outcome is {@link Outcome#OUT_OF_STOCK}. True only for that attempt: stock may change right after.
 */
public record ReserveResult(Outcome outcome, List<String> unavailableSkuIds) {

    public ReserveResult {
        unavailableSkuIds = List.copyOf(unavailableSkuIds);
        if ((outcome == Outcome.OUT_OF_STOCK) == unavailableSkuIds.isEmpty()) {
            throw new IllegalArgumentException("unavailableSkuIds must be set for OUT_OF_STOCK only");
        }
    }

    public enum Outcome {
        /** All lines are now held. */
        RESERVED,
        /** The same lines were already reserved for this checkout; nothing changed. */
        ALREADY_RESERVED,
        /** At least one line is short, or its SKU has no stock record; nothing was held. */
        OUT_OF_STOCK,
        /** The checkout was already released or cancelled; it can no longer reserve. */
        CHECKOUT_CLOSED,
        /** The checkout already reserved different lines; the original reservation stands. */
        LINES_MISMATCH
    }

    public static ReserveResult of(Outcome outcome) {
        return new ReserveResult(outcome, List.of());
    }

    public static ReserveResult outOfStock(List<String> skuIds) {
        return new ReserveResult(Outcome.OUT_OF_STOCK, skuIds);
    }
}

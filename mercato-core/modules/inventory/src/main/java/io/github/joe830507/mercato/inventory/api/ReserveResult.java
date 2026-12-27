package io.github.joe830507.mercato.inventory.api;

/**
 * Result of a reservation attempt.
 *
 * @param unavailableSkuId the first SKU found short; set only for {@link Outcome#OUT_OF_STOCK}
 */
public record ReserveResult(Outcome outcome, String unavailableSkuId) {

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
        return new ReserveResult(outcome, null);
    }

    public static ReserveResult outOfStock(String skuId) {
        return new ReserveResult(Outcome.OUT_OF_STOCK, skuId);
    }
}

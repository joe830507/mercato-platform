package io.github.joe830507.mercato.inventory.api;

/**
 * Manual stock change.
 *
 * @param adjustmentId idempotency key chosen by the caller
 * @param quantityDelta non-zero; negative removes available stock
 */
public record StockAdjustment(
        String adjustmentId,
        String sellerId,
        String skuId,
        int quantityDelta,
        String reason
) {

    public StockAdjustment {
        requireText(adjustmentId, "adjustmentId");
        requireText(sellerId, "sellerId");
        requireText(skuId, "skuId");
        requireText(reason, "reason");
        if (quantityDelta == 0) {
            throw new IllegalArgumentException("quantityDelta must not be zero");
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}

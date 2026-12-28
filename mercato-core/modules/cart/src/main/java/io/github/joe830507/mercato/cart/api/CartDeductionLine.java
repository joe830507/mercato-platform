package io.github.joe830507.mercato.cart.api;

/** Quantity of a SKU to deduct from a buyer's cart after checkout completes. */
public record CartDeductionLine(String skuId, int quantity) {

    public CartDeductionLine {
        if (skuId == null || skuId.isBlank()) {
            throw new IllegalArgumentException("skuId must not be null or blank");
        }
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive");
        }
    }
}

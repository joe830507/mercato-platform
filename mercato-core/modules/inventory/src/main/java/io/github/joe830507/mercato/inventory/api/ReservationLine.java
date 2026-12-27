package io.github.joe830507.mercato.inventory.api;

/** Quantity of one SKU within a checkout. */
public record ReservationLine(String skuId, int quantity) {

    public ReservationLine {
        if (skuId == null || skuId.isBlank()) {
            throw new IllegalArgumentException("skuId must not be blank");
        }
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive");
        }
    }
}

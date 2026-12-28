package io.github.joe830507.mercato.cart.api;

import java.util.List;
import java.util.Objects;

/**
 * A single SKU line in a buyer's cart, including both the price baseline from the most recent add
 * and the current catalog/inventory status.
 */
public record CartItemView(
        String skuId,
        String productId,
        String productTitle,
        String specName,
        String sellerId,
        int quantity,
        long addedPriceMinor,
        long currentPriceMinor,
        String currency,
        long addedPriceVersion,
        long currentPriceVersion,
        long lineTotalMinor,
        int availableQty,
        boolean priceChanged,
        boolean outOfStock,
        boolean insufficientStock,
        boolean unavailable,
        List<CartItemWarning> warnings
) {

    public CartItemView {
        if (skuId == null || skuId.isBlank()) {
            throw new IllegalArgumentException("skuId must not be null or blank");
        }
        Objects.requireNonNull(currency, "currency must not be null");
        if (quantity <= 0) {
            throw new IllegalArgumentException("quantity must be positive");
        }
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }
}

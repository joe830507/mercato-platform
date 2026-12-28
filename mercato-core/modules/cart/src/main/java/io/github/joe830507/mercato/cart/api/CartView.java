package io.github.joe830507.mercato.cart.api;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Buyer-facing cart snapshot enriched with current catalog prices and inventory availability.
 *
 * <p>All monetary amounts are in integer minor units (e.g. TWD cents). Line and cart totals that
 * would overflow are capped at {@link Long#MAX_VALUE}.
 */
public record CartView(
        String cartId,
        String buyerId,
        String currency,
        List<CartItemView> items,
        int itemCount,
        int totalQuantity,
        long totalAmountMinor,
        boolean hasWarnings,
        Instant updatedAt
) {

    public CartView {
        if (buyerId == null || buyerId.isBlank()) {
            throw new IllegalArgumentException("buyerId must not be null or blank");
        }
        Objects.requireNonNull(currency, "currency must not be null");
        items = items == null ? List.of() : List.copyOf(items);
    }
}

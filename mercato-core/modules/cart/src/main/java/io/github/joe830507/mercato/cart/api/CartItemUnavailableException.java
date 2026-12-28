package io.github.joe830507.mercato.cart.api;

import java.util.List;
import java.util.Objects;

/**
 * Thrown when attempting to add a SKU that cannot be purchased (draft, delisted, or unknown)
 * ({@code 409 ITEM_UNAVAILABLE}).
 */
public class CartItemUnavailableException extends RuntimeException {

    private final List<String> unavailableSkuIds;

    public CartItemUnavailableException(String skuId) {
        super("Item is unavailable: " + Objects.requireNonNull(skuId, "skuId must not be null"));
        this.unavailableSkuIds = List.of(skuId);
    }

    public List<String> getUnavailableSkuIds() {
        return unavailableSkuIds;
    }
}

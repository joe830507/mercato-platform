package io.github.joe830507.mercato.cart.api;

/** Structured warnings reported on a cart item when viewing the cart. Multiple flags may coexist. */
public enum CartItemWarning {
    /** Current catalog price differs from the price recorded on the most recent add. */
    PRICE_CHANGED,
    /** Current available stock is zero. */
    OUT_OF_STOCK,
    /** Current available stock is positive but less than the cart quantity. */
    INSUFFICIENT_STOCK,
    /** The SKU or its parent product is delisted, draft, or no longer exists. */
    ITEM_UNAVAILABLE
}

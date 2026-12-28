package io.github.joe830507.mercato.cart.api;

import java.util.Objects;

/**
 * Thrown when an additive cart mutation would exceed the configured per-SKU quantity limit or
 * maximum distinct SKU count ({@code 409 CART_LIMIT_EXCEEDED}).
 */
public class CartLimitExceededException extends RuntimeException {

    public enum LimitType {
        MAX_ITEM_QUANTITY,
        MAX_DISTINCT_SKUS
    }

    private final String skuId;
    private final LimitType limitType;
    private final int limit;
    private final int attempted;

    public CartLimitExceededException(String skuId, LimitType limitType, int limit, int attempted, String message) {
        super(message);
        this.skuId = Objects.requireNonNull(skuId, "skuId must not be null");
        this.limitType = Objects.requireNonNull(limitType, "limitType must not be null");
        this.limit = limit;
        this.attempted = attempted;
    }

    public String getSkuId() {
        return skuId;
    }

    public LimitType getLimitType() {
        return limitType;
    }

    public int getLimit() {
        return limit;
    }

    public int getAttempted() {
        return attempted;
    }
}

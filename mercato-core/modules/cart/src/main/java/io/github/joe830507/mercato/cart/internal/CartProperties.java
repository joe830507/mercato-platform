package io.github.joe830507.mercato.cart.internal;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Configurable limits for the shopping cart module ({@code mercato.cart.*}). */
@ConfigurationProperties(prefix = "mercato.cart")
public class CartProperties {

    public static final int DEFAULT_MAX_ITEM_QUANTITY = 99;
    public static final int DEFAULT_MAX_DISTINCT_SKUS = 50;

    private int maxItemQuantity = DEFAULT_MAX_ITEM_QUANTITY;
    private int maxDistinctSkus = DEFAULT_MAX_DISTINCT_SKUS;

    public int getMaxItemQuantity() {
        return maxItemQuantity;
    }

    public void setMaxItemQuantity(int maxItemQuantity) {
        if (maxItemQuantity < 1) {
            throw new IllegalArgumentException("mercato.cart.max-item-quantity must be at least 1");
        }
        this.maxItemQuantity = maxItemQuantity;
    }

    public int getMaxDistinctSkus() {
        return maxDistinctSkus;
    }

    public void setMaxDistinctSkus(int maxDistinctSkus) {
        if (maxDistinctSkus < 1) {
            throw new IllegalArgumentException("mercato.cart.max-distinct-skus must be at least 1");
        }
        this.maxDistinctSkus = maxDistinctSkus;
    }
}

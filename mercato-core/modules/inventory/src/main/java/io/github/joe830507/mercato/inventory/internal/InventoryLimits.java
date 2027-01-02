package io.github.joe830507.mercato.inventory.internal;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The purchase limits that cart, checkout and inventory share (ordering design, section 11). The values live in
 * the application's configuration only, so there are no defaults here: a missing one stops the startup.
 */
@ConfigurationProperties("mercato.purchase-limits")
record InventoryLimits(Integer maxDistinctSkus, Integer maxQtyPerSku) {

    InventoryLimits {
        require(maxDistinctSkus, 100, "max-distinct-skus");
        require(maxQtyPerSku, 999, "max-qty-per-sku");
    }

    private static void require(Integer value, int max, String name) {
        if (value == null || value < 1 || value > max) {
            throw new IllegalStateException("mercato.purchase-limits." + name + " must be set, from 1 to " + max);
        }
    }
}

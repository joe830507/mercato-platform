package io.github.joe830507.mercato.cart.internal;

import io.github.joe830507.mercato.catalog.api.SkuAttribute;
import java.util.List;

/** The response of the cart API. Every field is always written, as {@code null} where it is unknown. */
record CartView(
        List<Item> items,
        int distinctSkuCount,
        long totalQuantity,
        Long totalAmountMinor,
        String currency,
        CartLimits limits) {

    /** In the order in which they are listed. */
    enum Warning {
        ITEM_UNAVAILABLE, PRICE_CHANGED, OUT_OF_STOCK, INSUFFICIENT_STOCK
    }

    record Item(
            String skuId,
            String productId,
            String productTitle,
            String specName,
            List<SkuAttribute> attributes,
            String imageUrl,
            int quantity,
            long addedPriceMinor,
            String addedCurrency,
            Long currentPriceMinor,
            String currentCurrency,
            Long subtotalMinor,
            List<Warning> warnings) {
    }
}

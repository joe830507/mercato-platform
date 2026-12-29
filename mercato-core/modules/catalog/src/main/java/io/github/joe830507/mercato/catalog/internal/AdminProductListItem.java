package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.ProductStatus;
import java.time.Instant;

/** The prices cover ACTIVE SKUs only, and are null if there are none. */
record AdminProductListItem(
        String productId,
        String title,
        ProductStatus status,
        String categoryId,
        Instant createdAt,
        int skuCount,
        Long minPriceMinor,
        Long maxPriceMinor) {

    /** All fields are optional; the category includes its descendants. */
    record Filter(ProductStatus status, String categoryId, Cursor after) {
    }

    /** The last row of the previous page. */
    record Cursor(Instant createdAt, String productId) {
    }
}

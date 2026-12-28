package io.github.joe830507.mercato.catalog.api;

/** Events on {@code mercato.catalog.events.v1}, partitioned by product ID. */
public final class CatalogEvents {

    /** Any change to a product or its SKUs. Its data is the full {@link ProductSnapshot}. */
    public static final String PRODUCT_CHANGED = "mercato.product.changed";

    public static final int PRODUCT_CHANGED_SCHEMA_VERSION = 1;

    private CatalogEvents() {
    }
}

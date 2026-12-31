package io.github.joe830507.mercato.catalog.api;

/** Events on {@code mercato.catalog.events.v1}, partitioned by product ID or category ID. */
public final class CatalogEvents {

    /** Any change to a product or its SKUs. Its data is the full {@link ProductSnapshot}. */
    public static final String PRODUCT_CHANGED = "mercato.product.changed";

    public static final int PRODUCT_CHANGED_SCHEMA_VERSION = 1;

    /** A category was created, renamed or deleted. Its data is a {@link CategorySnapshot}. */
    public static final String CATEGORY_CHANGED = "mercato.category.changed";

    public static final int CATEGORY_CHANGED_SCHEMA_VERSION = 1;

    private CatalogEvents() {
    }
}

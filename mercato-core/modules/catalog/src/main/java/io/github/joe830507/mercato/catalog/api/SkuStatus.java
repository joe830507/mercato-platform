package io.github.joe830507.mercato.catalog.api;

/** Buyers see a SKU only if both it and its product are active. New SKUs start {@link #ACTIVE}. */
public enum SkuStatus {
    ACTIVE,
    INACTIVE
}

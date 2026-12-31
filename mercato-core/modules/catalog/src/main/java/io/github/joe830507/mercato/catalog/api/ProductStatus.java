package io.github.joe830507.mercato.catalog.api;

/**
 * Buyers only ever see {@link #ACTIVE} products that have at least one active SKU. A product that has
 * been listed never returns to draft, and an archived one never changes status again.
 */
public enum ProductStatus {
    DRAFT,
    ACTIVE,
    INACTIVE,
    ARCHIVED;

    public boolean canChangeTo(ProductStatus target) {
        return switch (this) {
            case DRAFT, INACTIVE -> target == ACTIVE || target == ARCHIVED;
            case ACTIVE -> target == INACTIVE || target == ARCHIVED;
            case ARCHIVED -> false;
        };
    }
}

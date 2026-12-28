package io.github.joe830507.mercato.catalog.api;

/**
 * Buyers only ever see {@link #ACTIVE} products that have at least one active SKU. A product that has
 * been listed never returns to draft.
 */
public enum ProductStatus {
    DRAFT,
    ACTIVE,
    INACTIVE;

    public boolean canChangeTo(ProductStatus target) {
        return switch (this) {
            case DRAFT, INACTIVE -> target == ACTIVE;
            case ACTIVE -> target == INACTIVE;
        };
    }
}

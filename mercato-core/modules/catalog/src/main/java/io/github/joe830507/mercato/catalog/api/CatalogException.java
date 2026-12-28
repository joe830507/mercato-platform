package io.github.joe830507.mercato.catalog.api;

/** A well-formed command that the current catalog state does not allow. Nothing was changed. */
public class CatalogException extends RuntimeException {

    public enum Reason {
        CATEGORY_NOT_FOUND,
        PRODUCT_NOT_FOUND,
        SKU_NOT_FOUND,
        DUPLICATE_ID,
        INVALID_STATUS_CHANGE
    }

    private final Reason reason;

    public CatalogException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return reason;
    }
}

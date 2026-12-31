package io.github.joe830507.mercato.catalog.api;

/** A well-formed command that the current catalog state does not allow. Nothing was changed. */
public class CatalogException extends RuntimeException {

    public enum Reason {
        CATEGORY_NOT_FOUND,
        PRODUCT_NOT_FOUND,
        SKU_NOT_FOUND,
        DUPLICATE_ID,
        INVALID_STATUS_TRANSITION,
        VERSION_CONFLICT,
        CATEGORY_NOT_LEAF,
        CATEGORY_HAS_CHILDREN,
        CATEGORY_HAS_PRODUCTS,
        CATEGORY_NAME_EXISTS,
        SKU_SPEC_NAMES_MISMATCH,
        SKU_SPEC_DUPLICATE,
        SKU_CODE_EXISTS,
        NO_ACTIVE_SKU,
        PRIMARY_IMAGE_REQUIRED,
        LAST_ACTIVE_SKU
    }

    private final Reason reason;
    private final Long currentVersion;
    private final String field;

    public CatalogException(Reason reason, String message) {
        this(reason, message, null, null);
    }

    private CatalogException(Reason reason, String message, Long currentVersion, String field) {
        super(message);
        this.reason = reason;
        this.currentVersion = currentVersion;
        this.field = field;
    }

    /** @param field path of the input at fault, for example {@code skus[1].skuCode} */
    public static CatalogException atField(Reason reason, String message, String field) {
        return new CatalogException(reason, message, null, field);
    }

    public static CatalogException versionConflict(String message, long currentVersion) {
        return new CatalogException(Reason.VERSION_CONFLICT, message, currentVersion, null);
    }

    public Reason reason() {
        return reason;
    }

    /** Set for {@link Reason#VERSION_CONFLICT} only. */
    public Long currentVersion() {
        return currentVersion;
    }

    /** The input at fault; {@code null} where the reason names none. */
    public String field() {
        return field;
    }
}

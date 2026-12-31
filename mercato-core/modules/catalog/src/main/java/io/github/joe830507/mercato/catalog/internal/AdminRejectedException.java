package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.CatalogException;
import io.github.joe830507.mercato.catalog.api.CatalogException.Reason;
import org.springframework.http.HttpStatus;

/**
 * A {@link CatalogException} as the admin API answers it: request content that is wrong is a 400, a missing
 * target of the URL a 404, and anything the current state does not allow a 409.
 */
class AdminRejectedException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final Long currentVersion;
    private final String field;

    private AdminRejectedException(HttpStatus status, String code, CatalogException cause) {
        super(cause.getMessage(), cause);
        this.status = status;
        this.code = code;
        this.currentVersion = cause.currentVersion();
        this.field = cause.field();
    }

    /**
     * @param categoryIsTarget whether the request is about an existing category named in its URL; otherwise a
     *     missing category is one that the request content refers to
     */
    static AdminRejectedException of(CatalogException cause, boolean categoryIsTarget) {
        Reason reason = cause.reason();
        boolean missingTarget = reason == Reason.PRODUCT_NOT_FOUND || reason == Reason.SKU_NOT_FOUND
                || reason == Reason.CATEGORY_NOT_FOUND && categoryIsTarget;
        if (missingTarget) {
            return new AdminRejectedException(HttpStatus.NOT_FOUND, "NOT_FOUND", cause);
        }
        if (reason == Reason.CATEGORY_NOT_FOUND) {
            return new AdminRejectedException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", cause);
        }
        return new AdminRejectedException(HttpStatus.CONFLICT, reason.name(), cause);
    }

    HttpStatus status() {
        return status;
    }

    String code() {
        return code;
    }

    /** Set for a version conflict only. */
    Long currentVersion() {
        return currentVersion;
    }

    /** The input at fault of a SKU conflict; {@code null} if none is known. */
    String field() {
        return field;
    }
}

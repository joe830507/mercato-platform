package io.github.joe830507.mercato.cart.internal;

import io.github.joe830507.mercato.cart.internal.CartMetrics.Rejection;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;

/** A request that the cart answers with an error. Thrown inside a transaction, it rolls that back. */
class CartProblem extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final Map<String, Object> details;
    private final Rejection rejection;

    private CartProblem(HttpStatus status, String code, String message, Map<String, Object> details,
            Rejection rejection, Throwable cause) {
        super(message, cause);
        this.status = status;
        this.code = code;
        this.details = details;
        this.rejection = rejection;
    }

    /** @param reason must not repeat what was sent */
    static CartProblem invalid(String field, String fieldCode, String reason) {
        return new CartProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", reason,
                Map.of("errors", List.of(Map.of("field", field, "code", fieldCode, "reason", reason))), null, null);
    }

    static CartProblem notInCart() {
        return new CartProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "The item is not in the cart", Map.of(), null, null);
    }

    static CartProblem itemUnavailable(String skuId) {
        return new CartProblem(HttpStatus.CONFLICT, "ITEM_UNAVAILABLE", "The item cannot be bought",
                Map.of("items", List.of(Map.of("skuId", skuId))), Rejection.ITEM_UNAVAILABLE, null);
    }

    /**
     * @param type {@link Rejection#DISTINCT_SKUS} or {@link Rejection#QTY_PER_SKU}
     * @param current the number of SKUs in the cart, or the quantity of this SKU in it
     */
    static CartProblem limitExceeded(Rejection type, int limit, int current, String skuId) {
        return new CartProblem(HttpStatus.CONFLICT, "CART_LIMIT_EXCEEDED", "The cart limit would be exceeded",
                Map.of("limitType", type.name(), "limit", limit, "current", current, "skuId", skuId), type, null);
    }

    /** Only for failures before a commit was attempted: the answer promises that nothing was written. */
    static CartProblem unavailable(Throwable cause) {
        return new CartProblem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE",
                "The cart is temporarily unavailable; try again", Map.of(), null, cause);
    }

    HttpStatus status() {
        return status;
    }

    String code() {
        return code;
    }

    Map<String, Object> details() {
        return details;
    }

    /** {@code null} unless this is a {@code 409}. */
    Rejection rejection() {
        return rejection;
    }
}

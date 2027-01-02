package io.github.joe830507.mercato.inventory.api;

/** State of a checkout's order, as far as its reservation is concerned. */
public enum CheckoutOrderState {
    PENDING_PAYMENT,
    /** Paid, including every later state such as preparing, shipped or completed. */
    PAID,
    CANCELLING,
    CANCELLED,
    EXPIRED,
    /** There is certainly no order for the checkout. */
    NOT_FOUND
}

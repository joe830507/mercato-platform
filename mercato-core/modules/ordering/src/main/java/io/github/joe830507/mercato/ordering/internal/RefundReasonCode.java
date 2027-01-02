package io.github.joe830507.mercato.ordering.internal;

/**
 * Refund reason codes shared by {@code payment_decisions} and {@code mercato.payment.request_refund}
 * (docs/design/ordering.md Section 2.3 & 7.3).
 */
enum RefundReasonCode {
    ORDER_CANCELLED,
    DUPLICATE_PAYMENT,
    LATE_PAYMENT,
    OUT_OF_STOCK,
    STOCK_NOT_RECOVERABLE
}

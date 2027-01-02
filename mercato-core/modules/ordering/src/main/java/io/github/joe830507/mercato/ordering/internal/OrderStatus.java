package io.github.joe830507.mercato.ordering.internal;

/**
 * Order lifecycle states (docs/design/ordering.md Section 3.1).
 */
enum OrderStatus {
    PENDING_PAYMENT,
    PAID,
    PREPARING,
    SHIPPED,
    DELIVERED,
    COMPLETED,
    CANCELLING,
    CANCELLED,
    EXPIRED
}

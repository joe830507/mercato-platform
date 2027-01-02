package io.github.joe830507.mercato.ordering.internal;

/**
 * Trigger codes written to {@code order_status_history} and {@code order_transition_rejections}
 * (docs/design/ordering.md Section 3.2).
 */
enum OrderTrigger {

    /** Creation history only (version 1); not a state transition. */
    CHECKOUT(null),
    PAYMENT_CONFIRMED(null),
    PAYMENT_TIMEOUT(null),
    LATE_PAYMENT(null),
    BUYER_CANCEL("cancel"),
    PAYMENT_RECOVERED(null),
    ACCEPT("accept"),
    STAFF_CANCEL("cancel"),
    SHIP("ship"),
    DELIVER("deliver"),
    CONFIRM_RECEIPT("confirm_receipt"),
    AUTO_COMPLETE(null),
    REFUND_COMPLETED(null);

    private final String rejectionAction;

    OrderTrigger(String rejectionAction) {
        this.rejectionAction = rejectionAction;
    }

    /** Action label for {@code mercato_ordering_transition_rejections_total}, or {@code null} for non-API triggers. */
    String rejectionAction() {
        return rejectionAction;
    }
}

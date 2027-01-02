package io.github.joe830507.mercato.ordering.internal;

/**
 * Event {@code data} payload for {@code mercato.payment.request_refund} v1
 * (docs/design/ordering.md Section 7.3, contracts/json-schema/payment-request-refund.v1.schema.json).
 * Intentionally carries no cancellation reason text and no recipient PII.
 */
record PaymentRequestRefundCommand(
        String checkoutId,
        String orderId,
        String paymentId,
        long amountMinor,
        String currency,
        String reasonCode
) {

    static final String EVENT_TYPE = "mercato.payment.request_refund";
    static final int SCHEMA_VERSION = 1;

    PaymentRequestRefundCommand {
        requireNonBlank(checkoutId, "checkoutId");
        requireNonBlank(orderId, "orderId");
        requireNonBlank(paymentId, "paymentId");
        if (amountMinor <= 0) {
            throw new IllegalArgumentException("amountMinor must be positive");
        }
        requireNonBlank(currency, "currency");
        requireNonBlank(reasonCode, "reasonCode");
    }

    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}

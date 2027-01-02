package io.github.joe830507.mercato.payment.internal.gateway;

import java.util.Objects;

/** {@code refundId} is also the provider's idempotency key and never changes. */
public record RefundRequest(
        String refundId,
        String paymentId,
        String paymentTransactionId,
        long amountMinor,
        String currency) {

    public RefundRequest {
        Objects.requireNonNull(refundId, "refundId");
        Objects.requireNonNull(paymentId, "paymentId");
        Objects.requireNonNull(paymentTransactionId, "paymentTransactionId");
        Objects.requireNonNull(currency, "currency");
    }
}

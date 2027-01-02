package io.github.joe830507.mercato.payment.internal.gateway;

import java.util.Objects;

public record RefundQuery(String refundId, String paymentTransactionId, String providerRefundId) {

    public RefundQuery {
        Objects.requireNonNull(refundId, "refundId");
        Objects.requireNonNull(paymentTransactionId, "paymentTransactionId");
    }
}

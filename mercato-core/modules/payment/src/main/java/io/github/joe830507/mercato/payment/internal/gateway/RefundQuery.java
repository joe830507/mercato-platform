package io.github.joe830507.mercato.payment.internal.gateway;

import java.util.Objects;

/**
 * Query parameters for {@link PaymentGateway#queryRefund(RefundQuery)}.
 *
 * <p>Implementations must resolve status authoritatively by {@code refundId} with precedence
 * {@code SUCCEEDED > PROCESSING > latest FAILED}. {@code providerRefundId} is only a hint and must
 * never hide a newer {@code SUCCEEDED} or {@code PROCESSING} refund attempt created after an
 * earlier failed {@code providerRefundId}.
 */
public record RefundQuery(String refundId, String paymentTransactionId, String providerRefundId) {

    public RefundQuery {
        Objects.requireNonNull(refundId, "refundId");
        Objects.requireNonNull(paymentTransactionId, "paymentTransactionId");
    }
}

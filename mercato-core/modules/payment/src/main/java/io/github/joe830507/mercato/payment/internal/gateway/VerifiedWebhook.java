package io.github.joe830507.mercato.payment.internal.gateway;

import java.time.Instant;
import java.util.Objects;

/**
 * Verified provider webhook notification parsed into internal gateway types. Never holds the raw webhook body,
 * signature header, or secret.
 */
public record VerifiedWebhook(
        String providerEventId,
        EventType eventType,
        String bodyHash,
        String paymentId,
        String refundId,
        String providerTransactionId,
        PaymentResult paymentResult,
        RefundResult refundResult,
        Long amountMinor,
        String currency,
        Instant signedAt) {

    public VerifiedWebhook {
        Objects.requireNonNull(providerEventId, "providerEventId");
        Objects.requireNonNull(eventType, "eventType");
        Objects.requireNonNull(bodyHash, "bodyHash");
        Objects.requireNonNull(signedAt, "signedAt");
    }

    public enum EventType {
        PAYMENT_SUCCEEDED,
        PAYMENT_FAILED,
        REFUND_SUCCEEDED,
        REFUND_FAILED,
        UNSUPPORTED
    }
}

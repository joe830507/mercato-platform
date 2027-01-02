package io.github.joe830507.mercato.payment.internal.gateway;

import java.time.Instant;
import java.util.Objects;

/**
 * {@code transactionId} is {@code null} when the provider never answered; {@code createdAt} narrows the search by
 * our own {@code paymentId}.
 */
public record PaymentQuery(String paymentId, String transactionId, Instant createdAt) {

    public PaymentQuery {
        Objects.requireNonNull(paymentId, "paymentId");
        Objects.requireNonNull(createdAt, "createdAt");
    }
}

package io.github.joe830507.mercato.payment.internal.gateway;

import java.util.Objects;

/**
 * {@code paymentMethodToken} is used once and never stored; {@link #toString()} omits it so it cannot leak to logs.
 */
public record ChargeRequest(
        String paymentId,
        String checkoutId,
        long amountMinor,
        String currency,
        String paymentMethodToken) {

    public ChargeRequest {
        Objects.requireNonNull(paymentId, "paymentId");
        Objects.requireNonNull(checkoutId, "checkoutId");
        Objects.requireNonNull(currency, "currency");
        Objects.requireNonNull(paymentMethodToken, "paymentMethodToken");
    }

    @Override
    public String toString() {
        return "ChargeRequest[paymentId=" + paymentId
                + ", checkoutId=" + checkoutId
                + ", amountMinor=" + amountMinor
                + ", currency=" + currency
                + "]";
    }
}

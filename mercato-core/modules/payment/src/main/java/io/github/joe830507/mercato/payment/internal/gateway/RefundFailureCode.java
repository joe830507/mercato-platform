package io.github.joe830507.mercato.payment.internal.gateway;

/** Normalized refund failure codes returned by a {@link PaymentGateway}. */
public enum RefundFailureCode {
    PROVIDER_REJECTED,
    INSUFFICIENT_FUNDS,
    CARD_EXPIRED,
    INVALID_REQUEST
}

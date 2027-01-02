package io.github.joe830507.mercato.payment.internal.gateway;

/** Normalized payment failure codes defined by the payment module (docs/design/payment.md §11.2). */
public enum PaymentFailureCode {
    CARD_DECLINED,
    INSUFFICIENT_FUNDS,
    CARD_EXPIRED,
    INVALID_PAYMENT_METHOD,
    AUTHENTICATION_REQUIRED,
    PROVIDER_REJECTED,
    NOT_PROCESSED,
    DEADLINE_PASSED
}

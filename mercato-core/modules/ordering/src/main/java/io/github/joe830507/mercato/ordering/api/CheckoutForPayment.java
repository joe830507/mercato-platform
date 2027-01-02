package io.github.joe830507.mercato.ordering.api;

import java.time.Instant;
import java.util.Objects;

/**
 * Read-only view of an order for the payment module (docs/design/ordering.md Section 7.1).
 * Contains no recipient PII and no item snapshots.
 */
public record CheckoutForPayment(
        String checkoutId,
        String buyerId,
        long amountMinor,
        String currency,
        Instant paymentDeadlineAt,
        PaymentEligibility eligibility
) {

    public CheckoutForPayment {
        if (checkoutId == null || checkoutId.isBlank()) {
            throw new IllegalArgumentException("checkoutId must not be blank");
        }
        if (buyerId == null || buyerId.isBlank()) {
            throw new IllegalArgumentException("buyerId must not be blank");
        }
        if (amountMinor <= 0) {
            throw new IllegalArgumentException("amountMinor must be positive");
        }
        if (currency == null || currency.isBlank()) {
            throw new IllegalArgumentException("currency must not be blank");
        }
        Objects.requireNonNull(paymentDeadlineAt, "paymentDeadlineAt must not be null");
        Objects.requireNonNull(eligibility, "eligibility must not be null");
    }
}

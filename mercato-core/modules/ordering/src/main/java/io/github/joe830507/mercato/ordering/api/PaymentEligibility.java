package io.github.joe830507.mercato.ordering.api;

/**
 * Payment eligibility of an order at query time (docs/design/ordering.md Section 7.1).
 */
public enum PaymentEligibility {
    PAYABLE,
    DEADLINE_PASSED,
    ALREADY_PAID,
    CLOSED
}

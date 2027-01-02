package io.github.joe830507.mercato.ordering.api;

import java.util.Optional;

/**
 * Public API boundary for the ordering module (docs/design/ordering.md Section 7.1).
 */
public interface OrderingModuleApi {

    /**
     * Read-only view for payment. Empty when no order exists for the checkout.
     * Equal to {@code paymentDeadlineAt} is {@link PaymentEligibility#PAYABLE};
     * strictly after {@code paymentDeadlineAt} is {@link PaymentEligibility#DEADLINE_PASSED}.
     */
    Optional<CheckoutForPayment> findCheckoutForPayment(String checkoutId);
}

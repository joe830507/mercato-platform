package io.github.joe830507.mercato.payment.internal.gateway;

import java.time.Instant;

/**
 * One payment provider. Implementations hold no database connection of ours while they wait, give up after
 * the configured gateway timeout (default 10 seconds), and report a timeout or broken connection as
 * {@code Indeterminate} instead of throwing.
 */
public interface PaymentGateway {

    /** Name used in the webhook path and stored with every payment, such as {@code "mock"}. */
    String provider();

    PaymentResult charge(ChargeRequest request);

    PaymentResult queryPayment(PaymentQuery query);

    RefundResult refund(RefundRequest request);

    RefundResult queryRefund(RefundQuery query);

    /** Records processed in {@code [from, to)}. Pass the cursor of the previous page, or {@code null} for the first. */
    SettlementPage fetchSettlementRecords(Instant from, Instant to, String cursor);
}

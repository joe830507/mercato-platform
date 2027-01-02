package io.github.joe830507.mercato.ordering.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.ordering.api.CheckoutForPayment;
import io.github.joe830507.mercato.ordering.api.PaymentEligibility;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Verifies {@code ordering.api.findCheckoutForPayment} across all order states and exact R2 deadline
 * boundaries (docs/design/ordering.md Section 7.1, ORD-QA-06).
 */
class OrderingQueryServiceTest extends OrderingTestBase {

    @Test
    void returnsEmptyWhenNoOrderExists() {
        assertThat(queryService.findCheckoutForPayment(newId("chk_missing"))).isEmpty();
    }

    @Test
    void rejectsBlankOrNullCheckoutId() {
        assertThatThrownBy(() -> queryService.findCheckoutForPayment(null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> queryService.findCheckoutForPayment("   "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void pendingPaymentBoundaryAlignsWithR2EqualIsPayableAndAfterIsDeadlinePassed() {
        Instant createdAt = BASE_TIME;
        Instant deadline = createdAt.plusSeconds(900);
        SeededOrder order = seedPendingOrder(createdAt, deadline);

        // Before deadline: PAYABLE
        clock.set(deadline.minusMillis(1));
        Optional<CheckoutForPayment> before = queryService.findCheckoutForPayment(order.checkoutId());
        assertThat(before).isPresent();
        assertThat(before.get()).isEqualTo(new CheckoutForPayment(
                order.checkoutId(), order.buyerId(), 128000L, "TWD", deadline, PaymentEligibility.PAYABLE));

        // Exactly at deadline: PAYABLE (R2)
        clock.set(deadline);
        assertThat(queryService.findCheckoutForPayment(order.checkoutId()).orElseThrow().eligibility())
                .isEqualTo(PaymentEligibility.PAYABLE);

        // 1 ms past deadline (even before expiry scan runs): DEADLINE_PASSED (R2)
        clock.set(deadline.plusMillis(1));
        assertThat(queryService.findCheckoutForPayment(order.checkoutId()).orElseThrow().eligibility())
                .isEqualTo(PaymentEligibility.DEADLINE_PASSED);
    }

    @ParameterizedTest
    @EnumSource(value = OrderStatus.class, names = {"PAID", "PREPARING", "SHIPPED", "DELIVERED", "COMPLETED"})
    void paidAndFulfillmentStatesReturnAlreadyPaid(OrderStatus status) {
        SeededOrder order = seedOrderInStatus(status);
        CheckoutForPayment view = queryService.findCheckoutForPayment(order.checkoutId()).orElseThrow();
        assertThat(view.eligibility()).isEqualTo(PaymentEligibility.ALREADY_PAID);
        assertThat(view.amountMinor()).isEqualTo(128000L);
        assertThat(view.currency()).isEqualTo("TWD");
    }

    @Test
    void expiredReturnsDeadlinePassedAndCancelStatesReturnClosed() {
        SeededOrder expired = seedOrderInStatus(OrderStatus.EXPIRED);
        assertThat(queryService.findCheckoutForPayment(expired.checkoutId()).orElseThrow().eligibility())
                .isEqualTo(PaymentEligibility.DEADLINE_PASSED);

        SeededOrder cancelling = seedOrderInStatus(OrderStatus.CANCELLING);
        assertThat(queryService.findCheckoutForPayment(cancelling.checkoutId()).orElseThrow().eligibility())
                .isEqualTo(PaymentEligibility.CLOSED);

        SeededOrder cancelled = seedOrderInStatus(OrderStatus.CANCELLED);
        assertThat(queryService.findCheckoutForPayment(cancelled.checkoutId()).orElseThrow().eligibility())
                .isEqualTo(PaymentEligibility.CLOSED);
    }
}

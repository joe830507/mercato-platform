package io.github.joe830507.mercato.ordering.internal;

import io.github.joe830507.mercato.ordering.api.CheckoutForPayment;
import io.github.joe830507.mercato.ordering.api.OrderingModuleApi;
import io.github.joe830507.mercato.ordering.api.PaymentEligibility;
import java.time.Clock;
import java.time.Instant;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Read-only query implementation of {@link OrderingModuleApi} (docs/design/ordering.md Section 7.1).
 */
@Service
class OrderingQueryService implements OrderingModuleApi {

    private final OrderRepository repository;
    private final Clock clock;
    private final TransactionTemplate readTransaction;

    OrderingQueryService(
            OrderRepository repository,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this.repository = repository;
        this.clock = clock;
        this.readTransaction = new TransactionTemplate(transactionManager);
        this.readTransaction.setReadOnly(true);
        this.readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Override
    public Optional<CheckoutForPayment> findCheckoutForPayment(String checkoutId) {
        if (checkoutId == null || checkoutId.isBlank()) {
            throw new IllegalArgumentException("checkoutId must not be blank");
        }
        return readTransaction.execute(status -> {
            repository.limitQueryWait();
            Instant now = clock.instant();
            return repository.findOrderForPayment(checkoutId)
                    .map(row -> new CheckoutForPayment(
                            row.checkoutId(),
                            row.buyerId(),
                            row.totalAmountMinor(),
                            row.currency(),
                            row.paymentDeadlineAt(),
                            determineEligibility(row.status(), row.paymentDeadlineAt(), now)));
        });
    }

    /**
     * Aligns with R2 (no deadline extension): {@code now <= paymentDeadlineAt} is {@code PAYABLE},
     * {@code now > paymentDeadlineAt} is {@code DEADLINE_PASSED}.
     */
    static PaymentEligibility determineEligibility(OrderStatus status, Instant paymentDeadlineAt, Instant now) {
        return switch (status) {
            case PENDING_PAYMENT -> !now.isAfter(paymentDeadlineAt)
                    ? PaymentEligibility.PAYABLE
                    : PaymentEligibility.DEADLINE_PASSED;
            case EXPIRED -> PaymentEligibility.DEADLINE_PASSED;
            case PAID, PREPARING, SHIPPED, DELIVERED, COMPLETED -> PaymentEligibility.ALREADY_PAID;
            case CANCELLING, CANCELLED -> PaymentEligibility.CLOSED;
        };
    }
}

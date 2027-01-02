package io.github.joe830507.mercato.ordering.internal;

import io.github.joe830507.mercato.inventory.api.CheckoutOrderLookup;
import io.github.joe830507.mercato.inventory.api.CheckoutOrderState;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** One read per orphan scan page (docs/design/ordering.md Section 6.4). */
@Service
class InventoryCheckoutOrderLookup implements CheckoutOrderLookup {

    private final OrderRepository repository;
    private final TransactionTemplate readTransaction;

    InventoryCheckoutOrderLookup(OrderRepository repository, PlatformTransactionManager transactionManager) {
        this.repository = repository;
        readTransaction = new TransactionTemplate(transactionManager);
        readTransaction.setReadOnly(true);
        readTransaction.setTimeout(10);
    }

    @Override
    public Map<String, CheckoutOrderState> findStates(Collection<String> checkoutIds) {
        if (checkoutIds.isEmpty()) {
            return Map.of();
        }
        return readTransaction.execute(transaction -> {
            repository.limitQueryWait();
            var statuses = repository.findStatuses(checkoutIds);
            // Only a successful query can establish absence. Errors must reach the scanner.
            Map<String, CheckoutOrderState> states = new HashMap<>();
            for (String id : checkoutIds) {
                states.put(id, switch (statuses.get(id)) {
                    case null -> CheckoutOrderState.NOT_FOUND;
                    case PENDING_PAYMENT -> CheckoutOrderState.PENDING_PAYMENT;
                    case PAID, PREPARING, SHIPPED, DELIVERED, COMPLETED -> CheckoutOrderState.PAID;
                    case CANCELLING -> CheckoutOrderState.CANCELLING;
                    case CANCELLED -> CheckoutOrderState.CANCELLED;
                    case EXPIRED -> CheckoutOrderState.EXPIRED;
                });
            }
            return states;
        });
    }
}

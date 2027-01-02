package io.github.joe830507.mercato.inventory.api;

import java.util.Collection;
import java.util.Map;

/**
 * Tells inventory what became of the orders of a set of checkouts. Implemented by {@code ordering}, so
 * that inventory does not depend on it; the orphan scan asks it (docs/design/inventory.md, section 4.4).
 */
public interface CheckoutOrderLookup {

    /**
     * Called without any inventory transaction or lock.
     *
     * <p>A checkout without an order must be listed as {@link CheckoutOrderState#NOT_FOUND}. A checkout
     * left out of the result counts as a failed lookup, never as a missing order.
     *
     * @throws RuntimeException if the states cannot be determined; never answer {@code NOT_FOUND} then
     */
    Map<String, CheckoutOrderState> findStates(Collection<String> checkoutIds);
}

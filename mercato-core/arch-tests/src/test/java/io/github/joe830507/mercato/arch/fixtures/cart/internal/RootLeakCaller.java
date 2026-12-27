package io.github.joe830507.mercato.arch.fixtures.cart.internal;

import io.github.joe830507.mercato.arch.fixtures.inventory.StockRepository;

/**
 * Synthetic fixture intentionally violating the API-only whitelist by accessing another module's root package.
 */
public final class RootLeakCaller {

    public int readStock() {
        return StockRepository.available();
    }
}

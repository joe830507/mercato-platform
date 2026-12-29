package io.github.joe830507.mercato.arch.fixtures.beta.internal;

import io.github.joe830507.mercato.arch.fixtures.alpha.internal.jooq.AlphaTable;

/**
 * Synthetic fixture intentionally using another module's generated jOOQ table.
 */
public final class JooqLeakCaller {

    public String leak() {
        return new AlphaTable().getName();
    }
}

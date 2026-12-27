package io.github.joe830507.mercato.arch.fixtures.beta.internal;

import io.github.joe830507.mercato.arch.fixtures.alpha.internal.ForbiddenTarget;

/**
 * Synthetic fixture intentionally violating cross-module internal encapsulation.
 */
public final class ViolatingCaller {

    public String leak() {
        return ForbiddenTarget.secret();
    }
}

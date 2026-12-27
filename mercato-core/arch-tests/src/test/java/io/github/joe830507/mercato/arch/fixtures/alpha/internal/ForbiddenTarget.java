package io.github.joe830507.mercato.arch.fixtures.alpha.internal;

/**
 * Synthetic fixture representing a module's private internal class for negative ArchUnit verification.
 */
public final class ForbiddenTarget {

    public static String secret() {
        return "internal-only";
    }
}

package io.github.joe830507.mercato.libs.eventenvelope;

import java.util.Objects;

/**
 * Currency-aware monetary value in integer minor units (per docs/mercato.md Section 7 & 9).
 */
public record Money(long amountMinor, String currency) {

    public Money {
        Objects.requireNonNull(currency, "currency must not be null");
        if (currency.isBlank()) {
            throw new IllegalArgumentException("currency must not be blank");
        }
    }
}

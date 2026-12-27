package io.github.joe830507.mercato.libs.eventenvelope;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Currency-aware monetary value in integer minor units (per docs/mercato.md Section 7 &amp; 9).
 */
public record Money(long amountMinor, String currency) {

    private static final Pattern ISO_CURRENCY_PATTERN = Pattern.compile("^[A-Z]{3}$");

    public Money {
        Objects.requireNonNull(currency, "currency must not be null");
        if (currency.isBlank()) {
            throw new IllegalArgumentException("currency must not be blank");
        }
        if (!ISO_CURRENCY_PATTERN.matcher(currency).matches()) {
            throw new IllegalArgumentException(
                    "currency must be a 3-letter uppercase ISO 4217 code, got: " + currency
            );
        }
    }

    public static Money of(long amountMinor, String currency) {
        return new Money(amountMinor, currency);
    }

    public static Money twd(long amountMinor) {
        return new Money(amountMinor, "TWD");
    }

    public Money add(Money other) {
        requireSameCurrency(other);
        return new Money(Math.addExact(this.amountMinor, other.amountMinor), this.currency);
    }

    public Money subtract(Money other) {
        requireSameCurrency(other);
        return new Money(Math.subtractExact(this.amountMinor, other.amountMinor), this.currency);
    }

    public boolean isNegative() {
        return amountMinor < 0;
    }

    private void requireSameCurrency(Money other) {
        Objects.requireNonNull(other, "other money must not be null");
        if (!this.currency.equals(other.currency)) {
            throw new IllegalArgumentException(
                    "Currency mismatch: " + this.currency + " vs " + other.currency
            );
        }
    }
}

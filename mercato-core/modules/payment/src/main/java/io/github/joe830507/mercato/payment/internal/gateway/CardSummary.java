package io.github.joe830507.mercato.payment.internal.gateway;

/** {@code brand} and {@code last4} may be {@code null}. */
public record CardSummary(String brand, String last4) {
}

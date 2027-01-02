package io.github.joe830507.mercato.ordering.internal;

final class CheckoutFailure extends RuntimeException {
    final String reason;

    CheckoutFailure(String reason) {
        this.reason = reason;
    }
}

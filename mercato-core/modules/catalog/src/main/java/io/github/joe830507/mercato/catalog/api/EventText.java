package io.github.joe830507.mercato.catalog.api;

import java.util.Objects;

/** Longest values the catalog accepts, so also the longest a valid product event can carry. */
final class EventText {

    static final int MAX_ID = 64;
    static final int MAX_NAME = 200;
    static final int MAX_DESCRIPTION = 10_000;
    static final int MAX_CURRENCY = 3;

    private EventText() {
    }

    static void require(String value, int maxLength, String field) {
        Objects.requireNonNull(value, () -> field + " must not be null");
        if (value.length() > maxLength) {
            throw new IllegalArgumentException(field + " must not be longer than " + maxLength + " characters");
        }
    }
}

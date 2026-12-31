package io.github.joe830507.mercato.catalog.api;

import java.util.Objects;

/**
 * Longest values a valid catalog event can carry, counted in code points like the database columns.
 * Consumers reject anything longer at once instead of failing on it again and again.
 */
final class EventText {

    static final int MAX_ID = 64;
    static final int MAX_NAME = 200;
    static final int MAX_DESCRIPTION = 10_000;
    static final int MAX_CURRENCY = 3;
    static final int MAX_BRAND = 100;
    static final int MAX_CATEGORY_NAME = 100;
    static final int MAX_SPEC_NAME = 512;
    static final int MAX_ATTRIBUTE_NAME = 30;
    static final int MAX_SKU_CODE = 64;
    static final int MAX_URL = 2048;

    private EventText() {
    }

    static void require(String value, int maxLength, String field) {
        Objects.requireNonNull(value, () -> field + " must not be null");
        if (value.codePointCount(0, value.length()) > maxLength) {
            throw new IllegalArgumentException(field + " must not be longer than " + maxLength + " characters");
        }
    }

    static void requireOptional(String value, int maxLength, String field) {
        if (value != null) {
            require(value, maxLength, field);
        }
    }
}

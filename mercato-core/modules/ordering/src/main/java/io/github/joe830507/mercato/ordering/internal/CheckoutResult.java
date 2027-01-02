package io.github.joe830507.mercato.ordering.internal;

import java.util.Map;

record CheckoutResult(int status, String code, Object body, boolean replayed) {
    CheckoutResult(int status, String code, Object body) {
        this(status, code, body, false);
    }

    static final CheckoutResult BUSY = error(409, "CHECKOUT_IN_PROGRESS");
    static final CheckoutResult CONFLICT = error(409, "IDEMPOTENCY_KEY_CONFLICT");
    static final CheckoutResult LIMITED = error(429, "RATE_LIMITED");
    static final CheckoutResult UNAVAILABLE = error(503, "SERVICE_UNAVAILABLE");
    static final CheckoutResult INTERNAL = error(500, "INTERNAL_ERROR");

    private static CheckoutResult error(int status, String code) {
        return new CheckoutResult(status, code, Map.of());
    }

    static CheckoutResult rejected(String code, Object items) {
        return new CheckoutResult(409, code, Map.of("items", items));
    }

    String metric() {
        if (replayed) {
            return "replayed";
        }
        if (status == 201) {
            return "created";
        }
        return switch (code) {
            case "CHECKOUT_IN_PROGRESS" -> "in_progress";
            case "IDEMPOTENCY_KEY_CONFLICT" -> "key_conflict";
            case "RATE_LIMITED" -> "rate_limited";
            case "ITEM_UNAVAILABLE", "PRICE_CHANGED", "OUT_OF_STOCK" -> code.toLowerCase(java.util.Locale.ROOT);
            default -> "failed";
        };
    }
}

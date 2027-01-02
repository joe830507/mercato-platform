package io.github.joe830507.mercato.ordering.internal;

import java.util.regex.Pattern;

final class OrderInput {

    private OrderInput() {
    }

    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_ORDER_NO_LENGTH = 64;
    private static final Pattern ORDER_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

    static void validateId(String orderId) {
        if (orderId == null || !ORDER_ID_PATTERN.matcher(orderId).matches()) {
            throw BuyerOrderProblem.invalid(
                    "orderId",
                    "INVALID_FORMAT",
                    "orderId must be 1 to 64 letters, digits, _ or -"
            );
        }
    }

    static OrderStatus parseStatus(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            return OrderStatus.valueOf(raw);
        } catch (IllegalArgumentException ex) {
            throw BuyerOrderProblem.invalid("status", "INVALID_VALUE", "status must be a valid OrderStatus");
        }
    }

    static String validateOrderNo(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        if (raw.length() > MAX_ORDER_NO_LENGTH || raw.codePoints().anyMatch(Character::isISOControl)) {
            throw BuyerOrderProblem.invalid(
                    "orderNo",
                    "INVALID_FORMAT",
                    "orderNo must be at most 64 non-control characters"
            );
        }
        return raw;
    }

    static int parseSize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return DEFAULT_PAGE_SIZE;
        }
        try {
            int parsed = Integer.parseInt(raw);
            if (parsed < 1 || parsed > MAX_PAGE_SIZE) {
                throw BuyerOrderProblem.invalid(
                        "size",
                        "INVALID_VALUE",
                        "size must be an integer between 1 and " + MAX_PAGE_SIZE
                );
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw BuyerOrderProblem.invalid(
                    "size",
                    "INVALID_VALUE",
                    "size must be an integer between 1 and " + MAX_PAGE_SIZE
            );
        }
    }
}

package io.github.joe830507.mercato.ordering.internal;

import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.BuyerOrderFilter;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.CursorPosition;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Opaque keyset pagination cursor for {@code GET /api/v1/orders}.
 * Binds position {@code (createdAt, orderId)} with a checksum covering {@code buyerId} and all active filters,
 * so tampered cursors, filter changes, or cross-buyer cursor reuse are rejected with {@code 400 INVALID_REQUEST}.
 */
final class BuyerOrderCursor {

    private static final Pattern FORMAT = Pattern.compile("(-?\\d{1,10}):(-?\\d{1,17}):([A-Za-z0-9_-]{1,64})");

    private BuyerOrderCursor() {
    }

    static String encode(CursorPosition position, String buyerId, BuyerOrderFilter filter) {
        long micros = ChronoUnit.MICROS.between(Instant.EPOCH, position.createdAt());
        int checksum = Objects.hash(
                buyerId,
                filter.status() == null ? null : filter.status().name(),
                filter.orderNo(),
                micros,
                position.orderId()
        );
        String payload = checksum + ":" + micros + ":" + position.orderId();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    static CursorPosition decode(String cursor, String buyerId, BuyerOrderFilter filter) {
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            Matcher matcher = FORMAT.matcher(decoded);
            if (matcher.matches()) {
                long micros = Long.parseLong(matcher.group(2));
                String orderId = matcher.group(3);
                CursorPosition position = new CursorPosition(
                        Instant.EPOCH.plus(micros, ChronoUnit.MICROS),
                        orderId
                );
                if (encode(position, buyerId, filter).equals(cursor)) {
                    return position;
                }
            }
        } catch (IllegalArgumentException ex) {
            // Malformed Base64 or out-of-range number: handled uniformly below without echoing input.
        }
        throw BuyerOrderProblem.invalid("cursor", "INVALID_CURSOR", "cursor is invalid or does not match the current query");
    }
}

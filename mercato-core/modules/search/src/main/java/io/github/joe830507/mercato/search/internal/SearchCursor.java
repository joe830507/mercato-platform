package io.github.joe830507.mercato.search.internal;

import io.github.joe830507.mercato.search.api.InvalidSearchException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Position after the last returned product. Its encoded form carries a checksum over the position and
 * the search it was issued for. That catches mistakes; it is not a signature, and need not be, because
 * a forged position reveals nothing that a search would not.
 *
 * @param rank relevance of that product, 0 for other orders
 * @param sortKey price in minor units, or listing time in microseconds since the epoch
 */
record SearchCursor(int rank, long sortKey, String productId) {

    private static final Pattern FORMAT = Pattern.compile("-?\\d{1,10}:(\\d):(\\d{1,19}):([A-Za-z0-9_-]{1,64})");

    /** @param conditions hash of everything that defines the search except the page */
    String encode(int conditions) {
        int checksum = Objects.hash(conditions, rank, sortKey, productId);
        String text = checksum + ":" + rank + ":" + sortKey + ":" + productId;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    static SearchCursor decode(String encoded, int conditions) {
        try {
            Matcher matcher = FORMAT.matcher(
                    new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8));
            if (matcher.matches()) {
                SearchCursor cursor = new SearchCursor(
                        Integer.parseInt(matcher.group(1)), Long.parseLong(matcher.group(2)), matcher.group(3));
                if (cursor.encode(conditions).equals(encoded)) {
                    return cursor;
                }
            }
        } catch (IllegalArgumentException ex) {
            // Not Base64, or a number out of range: reported below.
        }
        throw new InvalidSearchException("cursor is invalid or belongs to a different search");
    }
}

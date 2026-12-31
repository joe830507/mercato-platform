package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.CatalogText;
import io.github.joe830507.mercato.catalog.api.SkuAttribute;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;

/**
 * Identifies a combination of attributes regardless of their order, case or width. A hash, because five
 * full attributes are longer than a B-tree index entry may be.
 */
final class SpecKey {

    private record Pair(String name, String value) {
    }

    private SpecKey() {
    }

    static String of(List<SkuAttribute> attributes) {
        StringBuilder text = new StringBuilder();
        attributes.stream()
                .map(a -> new Pair(CatalogText.normalize(a.name()), CatalogText.normalize(a.value())))
                // By code point, which String.compareTo does not do outside the BMP.
                .sorted(Comparator.comparing((Pair pair) -> pair.name().codePoints().toArray(), Arrays::compare))
                .forEach(pair -> {
                    append(text, pair.name());
                    append(text, pair.value());
                });
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    /** The length in front keeps a separator inside a value from looking like the next one. */
    private static void append(StringBuilder text, String part) {
        text.append(part.codePointCount(0, part.length())).append(':').append(part);
    }
}

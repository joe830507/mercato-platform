package io.github.joe830507.mercato.catalog.api;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The one way catalog text is trimmed and normalized for comparison. {@code name_key}, {@code spec_key},
 * {@code brand_key} and the brand filter all use it, so changing it means recomputing all of them.
 * "Whitespace" is always Unicode {@code White_Space}.
 */
public final class CatalogText {

    private static final Pattern SPACES = Pattern.compile("\\p{IsWhite_Space}+");
    private static final Pattern EDGES = Pattern.compile("^\\p{IsWhite_Space}+|(?<!\\p{IsWhite_Space})\\p{IsWhite_Space}+$");

    private CatalogText() {
    }

    public static String trim(String value) {
        return EDGES.matcher(value).replaceAll("");
    }

    /** For comparison only; what is shown is always the original text. */
    public static String normalize(String value) {
        String lower = Normalizer.normalize(trim(value), Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return trim(SPACES.matcher(Normalizer.normalize(lower, Normalizer.Form.NFKC)).replaceAll(" "));
    }
}

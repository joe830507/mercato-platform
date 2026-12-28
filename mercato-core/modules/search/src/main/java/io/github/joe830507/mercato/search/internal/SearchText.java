package io.github.joe830507.mercato.search.internal;

import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Turns product text and keywords into the same normalized form: words of letters and digits,
 * separated by single spaces. Changing any of this requires rebuilding the index.
 *
 * <p>Each word is indexed by its single characters and its pairs of adjacent characters, so a
 * one-character term and the ubiquitous two-character Chinese words are both answered by the index.
 * Longer terms are narrowed down by all their pairs and then confirmed against the text, because
 * having every pair does not imply having them in a row.
 */
final class SearchText {

    private SearchText() {
    }

    static String normalize(String text) {
        // NFKC folds full-width letters and digits; lower-casing can denormalize, hence the second pass.
        String folded = Normalizer.normalize(
                Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT), Normalizer.Form.NFKC);
        StringBuilder words = new StringBuilder(folded.length());
        folded.codePoints().forEach(c -> {
            boolean insideWord = !words.isEmpty() && words.charAt(words.length() - 1) != ' ';
            if (Character.isLetterOrDigit(c) || Character.isAlphabetic(c) || (insideWord && isMark(c))) {
                words.appendCodePoint(c);
            } else if (insideWord && Character.getType(c) != Character.FORMAT) {
                words.append(' ');
            }
        });
        return words.toString().strip();
    }

    /** @param normalized output of {@link #normalize} */
    static List<String> terms(String normalized) {
        return normalized.isEmpty() ? List.of() : List.of(normalized.split(" ")).stream().distinct().toList();
    }

    /** Everything a product must be findable by. */
    static Set<String> indexTokens(String normalized) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String word : terms(normalized)) {
            word.codePoints().forEach(c -> tokens.add(Character.toString(c)));
            addPairs(word, tokens);
        }
        return tokens;
    }

    /** The most selective tokens of a term: its pairs, or the character itself. */
    static Set<String> queryTokens(List<String> terms) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String term : terms) {
            if (isSingleCharacter(term)) {
                tokens.add(term);
            } else {
                addPairs(term, tokens);
            }
        }
        return tokens;
    }

    /** Whether having the term's tokens already proves that the text contains it. */
    static boolean isProvenByTokens(String term) {
        return term.codePointCount(0, term.length()) <= 2;
    }

    private static boolean isSingleCharacter(String term) {
        return term.codePointCount(0, term.length()) == 1;
    }

    private static void addPairs(String word, Set<String> tokens) {
        int[] chars = word.codePoints().toArray();
        for (int i = 0; i + 1 < chars.length; i++) {
            tokens.add(new String(chars, i, 2));
        }
    }

    private static boolean isMark(int c) {
        int type = Character.getType(c);
        return type == Character.NON_SPACING_MARK
                || type == Character.COMBINING_SPACING_MARK
                || type == Character.ENCLOSING_MARK;
    }
}

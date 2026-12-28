package io.github.joe830507.mercato.search.api;

/**
 * Conditions are combined with AND; a {@code null} condition is not applied.
 *
 * @param keyword every whitespace-separated term must appear in the title or a listed SKU name, ignoring case
 * @param categoryId matches products of this category and all of its descendants
 * @param minPriceMinor inclusive; at least one listed SKU must be priced within the range
 * @param maxPriceMinor inclusive
 * @param sort {@code null} means {@link ProductSort#RELEVANCE}
 * @param cursor {@link ProductPage#nextCursor()} of the previous page, or {@code null} for the first
 */
public record ProductQuery(
        String keyword,
        String categoryId,
        Long minPriceMinor,
        Long maxPriceMinor,
        ProductSort sort,
        int size,
        String cursor) {

    public static final int DEFAULT_SIZE = 20;
    public static final int MAX_SIZE = 100;
    public static final int MAX_KEYWORD_LENGTH = 100;
}

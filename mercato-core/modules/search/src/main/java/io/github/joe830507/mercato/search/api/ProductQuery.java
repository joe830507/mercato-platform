package io.github.joe830507.mercato.search.api;

/**
 * Conditions are combined with AND; a {@code null} condition is not applied.
 *
 * @param keyword every whitespace-separated term must appear in the title, the brand, a listed SKU value or
 *        the name of a category the product is in, ignoring case
 * @param categoryId matches products of this category and all of its descendants
 * @param brand the whole brand, compared after {@code CatalogText.normalize}; symbols count
 * @param minPriceMinor inclusive; at least one listed SKU must be priced within the range
 * @param maxPriceMinor inclusive
 * @param sort {@code null} means {@link ProductSort#RELEVANCE}
 * @param cursor {@link ProductPage#nextCursor()} of the previous page, or {@code null} for the first
 */
public record ProductQuery(
        String keyword,
        String categoryId,
        String brand,
        Long minPriceMinor,
        Long maxPriceMinor,
        ProductSort sort,
        int size,
        String cursor) {

    public static final int DEFAULT_SIZE = 20;
    public static final int MAX_SIZE = 100;
    public static final int MAX_KEYWORD_LENGTH = 100;
    public static final int MAX_BRAND_LENGTH = 100;
}

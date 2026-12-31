package io.github.joe830507.mercato.search.api;

/**
 * Prices are those of the cheapest and the most expensive listed SKU.
 *
 * @param brand {@code null} when the product has none
 * @param primaryImageUrl {@code null} when the product has no image
 * @param inStock whether any listed SKU had stock when the search ran; for display only
 */
public record ProductHit(
        String productId, String categoryId, String title, String brand, String primaryImageUrl,
        long minPriceMinor, long maxPriceMinor, String currency, boolean inStock) {
}

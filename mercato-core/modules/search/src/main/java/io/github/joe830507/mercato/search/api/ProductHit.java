package io.github.joe830507.mercato.search.api;

/** Prices are those of the cheapest and the most expensive listed SKU. */
public record ProductHit(
        String productId, String categoryId, String title, long minPriceMinor, long maxPriceMinor, String currency) {
}

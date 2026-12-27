package io.github.joe830507.mercato.catalog.api;

/** @param priceVersion starts at 1 and increases by one each time the price really changes */
public record SkuSnapshot(
        String skuId,
        String sellerId,
        String specName,
        SkuStatus status,
        long priceMinor,
        String currency,
        long priceVersion) {
}

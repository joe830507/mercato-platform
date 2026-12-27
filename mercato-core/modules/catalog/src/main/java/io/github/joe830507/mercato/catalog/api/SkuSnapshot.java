package io.github.joe830507.mercato.catalog.api;

import java.util.Objects;

/** @param priceVersion starts at 1 and increases by one each time the price really changes */
public record SkuSnapshot(
        String skuId,
        String sellerId,
        String specName,
        SkuStatus status,
        long priceMinor,
        String currency,
        long priceVersion) {

    /** Rejects incomplete event data; the catalog itself never produces any. */
    public SkuSnapshot {
        Objects.requireNonNull(skuId, "skuId must not be null");
        Objects.requireNonNull(sellerId, "sellerId must not be null");
        Objects.requireNonNull(specName, "specName must not be null");
        Objects.requireNonNull(status, "status must not be null");
        Objects.requireNonNull(currency, "currency must not be null");
        if (priceMinor <= 0 || priceVersion < 1) {
            throw new IllegalArgumentException("priceMinor and priceVersion must be positive");
        }
    }
}

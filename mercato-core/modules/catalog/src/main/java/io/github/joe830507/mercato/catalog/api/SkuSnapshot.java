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

    /** Rejects incomplete or overlong event data; the catalog itself never produces any. */
    public SkuSnapshot {
        EventText.require(skuId, EventText.MAX_ID, "skuId");
        EventText.require(sellerId, EventText.MAX_ID, "sellerId");
        EventText.require(specName, EventText.MAX_NAME, "specName");
        Objects.requireNonNull(status, "status must not be null");
        EventText.require(currency, EventText.MAX_CURRENCY, "currency");
        if (priceMinor <= 0 || priceVersion < 1) {
            throw new IllegalArgumentException("priceMinor and priceVersion must be positive");
        }
    }
}

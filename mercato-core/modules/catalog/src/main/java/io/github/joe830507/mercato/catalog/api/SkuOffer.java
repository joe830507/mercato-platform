package io.github.joe830507.mercato.catalog.api;

/** What cart and checkout need to know about a SKU right now. */
public record SkuOffer(SkuSnapshot sku, String productId, String productTitle, ProductStatus productStatus) {

    public boolean available() {
        return productStatus == ProductStatus.ACTIVE && sku.status() == SkuStatus.ACTIVE;
    }
}

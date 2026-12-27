package io.github.joe830507.mercato.catalog.api;

import java.time.Instant;
import java.util.List;

/**
 * Complete state of a product at one version. Also the {@code data} of
 * {@link CatalogEvents#PRODUCT_CHANGED}, so changes to it must stay backward compatible.
 *
 * @param version increases by one with every change to the product or any of its SKUs
 * @param categoryPath every ancestor from the root down to {@code categoryId}, itself included
 * @param listedAt when the product last became {@code ACTIVE}; {@code null} for drafts
 * @param skus in display order
 */
public record ProductSnapshot(
        String productId,
        long version,
        ProductStatus status,
        String categoryId,
        List<String> categoryPath,
        String title,
        String description,
        Instant listedAt,
        List<SkuSnapshot> skus) {

    /** The SKUs buyers may see. When there are none, the product itself is hidden from them as well. */
    public List<SkuSnapshot> listedSkus() {
        return status == ProductStatus.ACTIVE
                ? skus.stream().filter(sku -> sku.status() == SkuStatus.ACTIVE).toList()
                : List.of();
    }
}

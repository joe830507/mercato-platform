package io.github.joe830507.mercato.catalog.api;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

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

    /** Rejects incomplete or overlong event data; the catalog itself never produces any. */
    public ProductSnapshot {
        EventText.require(productId, EventText.MAX_ID, "productId");
        Objects.requireNonNull(status, "status must not be null");
        EventText.require(categoryId, EventText.MAX_ID, "categoryId");
        EventText.require(title, EventText.MAX_NAME, "title");
        EventText.require(description, EventText.MAX_DESCRIPTION, "description");
        categoryPath = List.copyOf(categoryPath);
        categoryPath.forEach(id -> EventText.require(id, EventText.MAX_ID, "categoryPath"));
        skus.forEach(sku -> Objects.requireNonNull(sku, "skus must not contain null"));
        if (version < 1) {
            throw new IllegalArgumentException("version must be positive");
        }
        if (categoryPath.isEmpty() || !categoryPath.getLast().equals(categoryId)) {
            throw new IllegalArgumentException("categoryPath must end with categoryId");
        }
        if (status != ProductStatus.DRAFT && listedAt == null) {
            throw new IllegalArgumentException("listedAt must not be null for a listed product");
        }
    }

    /** The SKUs buyers may see. When there are none, the product itself is hidden from them as well. */
    public List<SkuSnapshot> listedSkus() {
        return status == ProductStatus.ACTIVE
                ? skus.stream().filter(sku -> sku.status() == SkuStatus.ACTIVE).toList()
                : List.of();
    }
}

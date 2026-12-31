package io.github.joe830507.mercato.catalog.api;

import java.util.List;

/**
 * @param sellerId owns the product and all its SKUs; cannot be changed later
 * @param brand optional
 * @param images in display order; may be empty, otherwise exactly one is primary
 */
public record NewProduct(
        String productId,
        String sellerId,
        String categoryId,
        String title,
        String description,
        String brand,
        List<ProductImage> images,
        List<NewSku> skus) {

    public NewProduct {
        images = images == null ? List.of() : List.copyOf(images);
        skus = List.copyOf(skus);
    }
}

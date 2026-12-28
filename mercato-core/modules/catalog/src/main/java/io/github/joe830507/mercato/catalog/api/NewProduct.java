package io.github.joe830507.mercato.catalog.api;

import java.util.List;

public record NewProduct(
        String productId, String categoryId, String title, String description, List<NewSku> skus) {

    public NewProduct {
        skus = List.copyOf(skus);
    }
}

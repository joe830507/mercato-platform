package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.ProductImage;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.SkuAttribute;
import io.github.joe830507.mercato.iam.api.ResourceNotFoundException;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Public buyer-facing reads. They come straight from the catalog, so delisting takes effect at once. */
@RestController
@RequestMapping("/api/v1/products")
class CatalogController {

    private final CatalogModuleApi catalog;

    CatalogController(CatalogModuleApi catalog) {
        this.catalog = catalog;
    }

    record CategoryResponse(String categoryId, String parentId, String name, long version) {
    }

    record ProductResponse(
            String productId, String categoryId, String title, String description, String brand,
            List<ProductImage> images, List<SkuResponse> skus) {
    }

    record SkuResponse(
            String skuId, String sellerId, String specName, List<SkuAttribute> attributes, String imageUrl,
            long priceMinor, String currency, long priceVersion) {
    }

    @GetMapping("/categories")
    List<CategoryResponse> categories() {
        return catalog.listCategories().stream()
                .map(c -> new CategoryResponse(c.categoryId(), c.parentId(), c.name(), c.version()))
                .toList();
    }

    /** The same answer for drafts, delisted and unknown products, so none of them can be told apart. */
    @GetMapping("/{productId}")
    ProductResponse product(@PathVariable String productId) {
        List<ProductSnapshot> found =
                Fields.isId(productId) ? catalog.findProducts(List.of(productId)) : List.of();
        return found.stream()
                .filter(p -> !p.listedSkus().isEmpty())
                .map(CatalogController::response)
                .findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Product not found"));
    }

    private static ProductResponse response(ProductSnapshot product) {
        return new ProductResponse(
                product.productId(), product.categoryId(), product.title(), product.description(),
                product.brand(), product.images(),
                product.listedSkus().stream()
                        .map(sku -> new SkuResponse(sku.skuId(), sku.sellerId(), sku.specName(), sku.attributes(),
                                sku.imageUrl(), sku.priceMinor(), sku.currency(), sku.priceVersion()))
                        .toList());
    }
}

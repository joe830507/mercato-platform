package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.libs.observability.CorrelationId;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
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

    record CategoryResponse(String categoryId, String parentId, String name) {
    }

    record ProductResponse(
            String productId, String categoryId, String title, String description, List<SkuResponse> skus) {
    }

    record SkuResponse(
            String skuId, String sellerId, String specName, long priceMinor, String currency, long priceVersion) {
    }

    @GetMapping("/categories")
    List<CategoryResponse> categories() {
        return catalog.listCategories().stream()
                .map(c -> new CategoryResponse(c.categoryId(), c.parentId(), c.name()))
                .toList();
    }

    @GetMapping("/{productId}")
    ProductResponse product(@PathVariable String productId) {
        List<ProductSnapshot> found =
                CatalogService.isId(productId) ? catalog.findProducts(List.of(productId)) : List.of();
        return found.stream()
                .filter(p -> !p.listedSkus().isEmpty())
                .map(CatalogController::response)
                .findFirst()
                .orElseThrow(ProductNotFoundException::new);
    }

    private static ProductResponse response(ProductSnapshot product) {
        return new ProductResponse(
                product.productId(), product.categoryId(), product.title(), product.description(),
                product.listedSkus().stream()
                        .map(sku -> new SkuResponse(sku.skuId(), sku.sellerId(), sku.specName(),
                                sku.priceMinor(), sku.currency(), sku.priceVersion()))
                        .toList());
    }

    /** The same answer for drafts, delisted and unknown products, so none of them can be told apart. */
    @ExceptionHandler(ProductNotFoundException.class)
    ProblemDetail productNotFound() {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, "Product not found");
        problem.setProperty("code", "NOT_FOUND");
        problem.setProperty("correlationId", CorrelationId.current());
        return problem;
    }

    private static final class ProductNotFoundException extends RuntimeException {
    }
}

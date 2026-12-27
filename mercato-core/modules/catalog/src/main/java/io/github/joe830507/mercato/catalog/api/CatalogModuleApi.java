package io.github.joe830507.mercato.catalog.api;

import io.github.joe830507.mercato.libs.eventenvelope.Money;
import java.util.Collection;
import java.util.List;

/**
 * Public API of the catalog module.
 *
 * <p>Commands join the caller's transaction or run in their own, and write a
 * {@link CatalogEvents#PRODUCT_CHANGED} event in that same transaction. A command that would change
 * nothing leaves the version alone and writes no event. A transaction that changes several products
 * must do so in product ID order, because each command locks its product until the transaction ends.
 *
 * <p>Malformed input throws {@link IllegalArgumentException}; input that the current state does not
 * allow throws {@link CatalogException}.
 */
public interface CatalogModuleApi {

    Category createCategory(NewCategory category);

    /** Parents always come before their children. */
    List<Category> listCategories();

    /** Creates a {@link ProductStatus#DRAFT}. */
    ProductSnapshot createProduct(NewProduct product);

    ProductSnapshot updateProduct(String productId, String categoryId, String title, String description);

    ProductSnapshot addSku(String productId, NewSku sku);

    ProductSnapshot renameSku(String skuId, String specName);

    /** Increases the SKU's price version by one, unless the price is already {@code price}. */
    ProductSnapshot changePrice(String skuId, Money price);

    ProductSnapshot changeStatus(String productId, ProductStatus status);

    ProductSnapshot changeSkuStatus(String skuId, SkuStatus status);

    /** Products in any status, in product ID order; unknown IDs are left out. */
    List<ProductSnapshot> findProducts(Collection<String> productIds);

    /** Pages through every product in any status. Start with an empty string. */
    List<String> listProductIds(String afterProductId, int limit);

    /** SKUs of products in any status, in SKU ID order; unknown IDs are left out. */
    List<SkuOffer> findSkus(Collection<String> skuIds);
}

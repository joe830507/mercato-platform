package io.github.joe830507.mercato.catalog.api;

import io.github.joe830507.mercato.libs.eventenvelope.Money;
import java.util.Collection;
import java.util.List;

/**
 * Public API of the catalog module.
 *
 * <p>Commands join the caller's transaction or run in their own, and write a
 * {@link CatalogEvents#PRODUCT_CHANGED} or {@link CatalogEvents#CATEGORY_CHANGED} event in that same
 * transaction. They check no permissions and write no audit log: the admin API does both.
 *
 * <p>Every change to an existing product or category states the version it was based on, and fails with
 * {@link CatalogException.Reason#VERSION_CONFLICT} if that is no longer current. A SKU has no version of
 * its own: its commands take the product's. A command that would change nothing leaves the version alone
 * and writes no event.
 *
 * <p>A transaction that changes several products must do so in product ID order, because each command
 * locks its product until the transaction ends.
 *
 * <p>Malformed input throws {@link IllegalArgumentException}; input that the current state does not
 * allow throws {@link CatalogException}.
 */
public interface CatalogModuleApi {

    Category createCategory(NewCategory category);

    Category renameCategory(String categoryId, long expectedVersion, String name);

    /** Only a category without subcategories and products can be deleted. */
    void deleteCategory(String categoryId, long expectedVersion);

    /** Parents always come before their children. */
    List<Category> listCategories();

    /** Creates a {@link ProductStatus#DRAFT}. */
    ProductSnapshot createProduct(NewProduct product);

    /** Replaces all these values. Of an archived product only the category can be changed. */
    ProductSnapshot updateProduct(
            String productId, long expectedVersion, String categoryId, String title, String description,
            String brand, List<ProductImage> images);

    ProductSnapshot addSku(String productId, long expectedVersion, NewSku sku);

    /** Replaces all these values. */
    ProductSnapshot updateSku(
            String skuId, long expectedVersion, String skuCode, List<SkuAttribute> attributes, String imageUrl);

    /** Increases the SKU's price version by one, unless the price is already {@code price}. */
    ProductSnapshot changePrice(String skuId, long expectedVersion, Money price);

    ProductSnapshot changeStatus(String productId, long expectedVersion, ProductStatus status);

    ProductSnapshot changeSkuStatus(String skuId, long expectedVersion, SkuStatus status);

    /** Products in any status, in product ID order; unknown IDs are left out. */
    List<ProductSnapshot> findProducts(Collection<String> productIds);

    /** Pages through every product in any status. Start with an empty string. */
    List<String> listProductIds(String afterProductId, int limit);

    /** SKUs of products in any status, in SKU ID order; unknown IDs are left out. */
    List<SkuOffer> findSkus(Collection<String> skuIds);
}

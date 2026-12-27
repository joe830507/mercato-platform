package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.Category;
import io.github.joe830507.mercato.catalog.api.NewCategory;
import io.github.joe830507.mercato.catalog.api.NewProduct;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuOffer;
import io.github.joe830507.mercato.catalog.api.SkuSnapshot;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for the {@code mercato_catalog} schema. Callers own transactions, validation and time. */
@Repository
class CatalogRepository {

    private static final String SKU_COLUMNS =
            "s.sku_id, s.seller_id, s.spec_name, s.status AS sku_status, s.price_minor, s.currency, s.price_version";

    private final JdbcClient jdbc;

    CatalogRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    Optional<Category> findCategory(String categoryId) {
        return jdbc.sql("SELECT * FROM mercato_catalog.category WHERE category_id = :categoryId")
                .param("categoryId", categoryId)
                .query((rs, row) -> category(rs))
                .optional();
    }

    List<Category> listCategories() {
        return jdbc.sql("SELECT * FROM mercato_catalog.category ORDER BY cardinality(path), category_id")
                .query((rs, row) -> category(rs))
                .list();
    }

    /** @return false if the ID is taken */
    boolean insertCategory(NewCategory category, List<String> path, OffsetDateTime now) {
        return jdbc.sql("""
                        INSERT INTO mercato_catalog.category (category_id, parent_id, name, path, created_at)
                        VALUES (:categoryId, :parentId, :name, :path, :now)
                        ON CONFLICT (category_id) DO NOTHING
                        """)
                .param("categoryId", category.categoryId())
                .param("parentId", category.parentId())
                .param("name", category.name())
                .param("path", path.toArray(String[]::new))
                .param("now", now)
                .update() == 1;
    }

    /** @return false if the ID is taken */
    boolean insertProduct(NewProduct product, OffsetDateTime now) {
        return jdbc.sql("""
                        INSERT INTO mercato_catalog.product
                            (product_id, category_id, title, description, status, version, created_at, updated_at)
                        VALUES (:productId, :categoryId, :title, :description, 'DRAFT', 1, :now, :now)
                        ON CONFLICT (product_id) DO NOTHING
                        """)
                .param("productId", product.productId())
                .param("categoryId", product.categoryId())
                .param("title", product.title())
                .param("description", product.description())
                .param("now", now)
                .update() == 1;
    }

    /** The caller must hold the product's lock. @return false if the ID is taken */
    boolean insertSku(String productId, NewSku sku, OffsetDateTime now) {
        return jdbc.sql("""
                        INSERT INTO mercato_catalog.sku
                            (sku_id, product_id, position, seller_id, spec_name, status,
                             price_minor, currency, price_version, created_at, updated_at)
                        SELECT :skuId, :productId, COALESCE(MAX(position), 0) + 1, :sellerId, :specName, 'ACTIVE',
                               :priceMinor, :currency, 1, :now, :now
                          FROM mercato_catalog.sku
                         WHERE product_id = :productId
                        ON CONFLICT (sku_id) DO NOTHING
                        """)
                .param("skuId", sku.skuId())
                .param("productId", productId)
                .param("sellerId", sku.sellerId())
                .param("specName", sku.specName())
                .param("priceMinor", sku.price().amountMinor())
                .param("currency", sku.price().currency())
                .param("now", now)
                .update() == 1;
    }

    /** Serializes all changes to a product and its SKUs. */
    Optional<ProductStatus> lockProduct(String productId) {
        return jdbc.sql("SELECT status FROM mercato_catalog.product WHERE product_id = :productId FOR UPDATE")
                .param("productId", productId)
                .query((rs, row) -> ProductStatus.valueOf(rs.getString("status")))
                .optional();
    }

    Optional<String> findProductIdOfSku(String skuId) {
        return jdbc.sql("SELECT product_id FROM mercato_catalog.sku WHERE sku_id = :skuId")
                .param("skuId", skuId)
                .query(String.class)
                .optional();
    }

    /** @return false if nothing differs from the current values */
    boolean updateDetails(String productId, String categoryId, String title, String description) {
        return jdbc.sql("""
                        UPDATE mercato_catalog.product
                           SET category_id = :categoryId, title = :title, description = :description
                         WHERE product_id = :productId
                           AND (category_id, title, description) IS DISTINCT FROM (:categoryId, :title, :description)
                        """)
                .param("productId", productId)
                .param("categoryId", categoryId)
                .param("title", title)
                .param("description", description)
                .update() == 1;
    }

    void updateStatus(String productId, ProductStatus status, OffsetDateTime now) {
        jdbc.sql("""
                        UPDATE mercato_catalog.product
                           SET status = :status,
                               listed_at = CASE WHEN :status = 'ACTIVE' THEN :now ELSE listed_at END
                         WHERE product_id = :productId
                        """)
                .param("productId", productId)
                .param("status", status.name())
                .param("now", now)
                .update();
    }

    /** @return false if the SKU already has this price */
    boolean updatePrice(String skuId, long priceMinor, String currency, OffsetDateTime now) {
        return jdbc.sql("""
                        UPDATE mercato_catalog.sku
                           SET price_minor = :priceMinor, currency = :currency,
                               price_version = price_version + 1, updated_at = :now
                         WHERE sku_id = :skuId
                           AND (price_minor, currency) IS DISTINCT FROM (:priceMinor, :currency)
                        """)
                .param("skuId", skuId)
                .param("priceMinor", priceMinor)
                .param("currency", currency)
                .param("now", now)
                .update() == 1;
    }

    /** @return false if the SKU already has this name */
    boolean updateSpecName(String skuId, String specName, OffsetDateTime now) {
        return jdbc.sql("""
                        UPDATE mercato_catalog.sku
                           SET spec_name = :specName, updated_at = :now
                         WHERE sku_id = :skuId
                           AND spec_name <> :specName
                        """)
                .param("skuId", skuId)
                .param("specName", specName)
                .param("now", now)
                .update() == 1;
    }

    /** @return false if the SKU already has this status */
    boolean updateSkuStatus(String skuId, SkuStatus status, OffsetDateTime now) {
        return jdbc.sql("""
                        UPDATE mercato_catalog.sku
                           SET status = :status, updated_at = :now
                         WHERE sku_id = :skuId
                           AND status <> :status
                        """)
                .param("skuId", skuId)
                .param("status", status.name())
                .param("now", now)
                .update() == 1;
    }

    void incrementVersion(String productId, OffsetDateTime now) {
        jdbc.sql("""
                        UPDATE mercato_catalog.product
                           SET version = version + 1, updated_at = :now
                         WHERE product_id = :productId
                        """)
                .param("productId", productId)
                .param("now", now)
                .update();
    }

    /** One statement on purpose: version, prices and names must come from the same moment. */
    List<ProductSnapshot> findProducts(Collection<String> productIds) {
        return jdbc.sql("""
                        SELECT p.product_id, p.version, p.status, p.category_id, c.path, p.title, p.description,
                               p.listed_at, %s
                          FROM mercato_catalog.product p
                          JOIN mercato_catalog.category c USING (category_id)
                          LEFT JOIN mercato_catalog.sku s USING (product_id)
                         WHERE p.product_id = ANY (:productIds)
                         ORDER BY p.product_id, s.position
                        """.formatted(SKU_COLUMNS))
                .param("productIds", productIds.toArray(String[]::new))
                .query(CatalogRepository::products);
    }

    List<String> listProductIds(String afterProductId, int limit) {
        return jdbc.sql("""
                        SELECT product_id
                          FROM mercato_catalog.product
                         WHERE product_id > :after
                         ORDER BY product_id
                         LIMIT :limit
                        """)
                .param("after", afterProductId)
                .param("limit", limit)
                .query(String.class)
                .list();
    }

    List<SkuOffer> findSkus(Collection<String> skuIds) {
        return jdbc.sql("""
                        SELECT p.product_id, p.title, p.status, %s
                          FROM mercato_catalog.sku s
                          JOIN mercato_catalog.product p USING (product_id)
                         WHERE s.sku_id = ANY (:skuIds)
                         ORDER BY s.sku_id
                        """.formatted(SKU_COLUMNS))
                .param("skuIds", skuIds.toArray(String[]::new))
                .query((rs, row) -> new SkuOffer(
                        sku(rs),
                        rs.getString("product_id"),
                        rs.getString("title"),
                        ProductStatus.valueOf(rs.getString("status"))))
                .list();
    }

    private static List<ProductSnapshot> products(ResultSet rs) throws SQLException {
        List<ProductSnapshot> products = new ArrayList<>();
        while (rs.next()) {
            String productId = rs.getString("product_id");
            if (products.isEmpty() || !products.getLast().productId().equals(productId)) {
                OffsetDateTime listedAt = rs.getObject("listed_at", OffsetDateTime.class);
                products.add(new ProductSnapshot(
                        productId,
                        rs.getLong("version"),
                        ProductStatus.valueOf(rs.getString("status")),
                        rs.getString("category_id"),
                        strings(rs, "path"),
                        rs.getString("title"),
                        rs.getString("description"),
                        listedAt == null ? null : listedAt.toInstant(),
                        new ArrayList<>()));
            }
            if (rs.getString("sku_id") != null) {
                products.getLast().skus().add(sku(rs));
            }
        }
        return products;
    }

    private static SkuSnapshot sku(ResultSet rs) throws SQLException {
        return new SkuSnapshot(
                rs.getString("sku_id"),
                rs.getString("seller_id"),
                rs.getString("spec_name"),
                SkuStatus.valueOf(rs.getString("sku_status")),
                rs.getLong("price_minor"),
                rs.getString("currency"),
                rs.getLong("price_version"));
    }

    private static Category category(ResultSet rs) throws SQLException {
        return new Category(
                rs.getString("category_id"), rs.getString("parent_id"), rs.getString("name"), strings(rs, "path"));
    }

    private static List<String> strings(ResultSet rs, String column) throws SQLException {
        return List.of((String[]) rs.getArray(column).getArray());
    }
}

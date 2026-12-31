package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.Category;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductImage;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuAttribute;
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
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/** SQL for the {@code mercato_catalog} schema. Callers own transactions, validation and time. */
@Repository
class CatalogRepository {

    private static final String SKU_COLUMNS = "s.sku_id, s.seller_id AS sku_seller_id, s.sku_code, s.attributes,"
            + " s.image_url, s.status AS sku_status, s.price_minor, s.currency, s.price_version";

    private static final TypeReference<List<SkuAttribute>> ATTRIBUTES = new TypeReference<>() { };
    private static final TypeReference<List<ProductImage>> IMAGES = new TypeReference<>() { };

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    CatalogRepository(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    Optional<Category> findCategory(String categoryId) {
        return selectCategory(categoryId, "");
    }

    /** Lets others attach products to the category meanwhile, but not change it. */
    Optional<Category> lockCategoryShared(String categoryId) {
        return selectCategory(categoryId, " FOR SHARE");
    }

    Optional<Category> lockCategory(String categoryId) {
        return selectCategory(categoryId, " FOR UPDATE");
    }

    private Optional<Category> selectCategory(String categoryId, String lock) {
        return jdbc.sql("SELECT * FROM mercato_catalog.category WHERE category_id = :categoryId" + lock)
                .param("categoryId", categoryId)
                .query((rs, row) -> category(rs))
                .optional();
    }

    List<Category> listCategories() {
        return jdbc.sql("SELECT * FROM mercato_catalog.category ORDER BY cardinality(path), category_id")
                .query((rs, row) -> category(rs))
                .list();
    }

    boolean hasSubcategories(String categoryId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM mercato_catalog.category WHERE parent_id = :categoryId)")
                .param("categoryId", categoryId)
                .query(Boolean.class)
                .single();
    }

    /** Products in any status. */
    boolean hasProducts(String categoryId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM mercato_catalog.product WHERE category_id = :categoryId)")
                .param("categoryId", categoryId)
                .query(Boolean.class)
                .single();
    }

    boolean categoryNameExists(String parentId, String nameKey, String exceptCategoryId) {
        return jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM mercato_catalog.category
                                        WHERE parent_id IS NOT DISTINCT FROM CAST(:parentId AS text)
                                          AND name_key = :nameKey AND category_id <> :except)
                        """)
                .param("parentId", parentId)
                .param("nameKey", nameKey)
                .param("except", exceptCategoryId)
                .query(Boolean.class)
                .single();
    }

    /** @return false if the ID is taken */
    boolean insertCategory(Category category, String nameKey, OffsetDateTime now) {
        return jdbc.sql("""
                        INSERT INTO mercato_catalog.category
                            (category_id, parent_id, name, name_key, path, version, created_at, updated_at)
                        VALUES (:categoryId, :parentId, :name, :nameKey, :path, 1, :now, :now)
                        ON CONFLICT (category_id) DO NOTHING
                        """)
                .param("categoryId", category.categoryId())
                .param("parentId", category.parentId())
                .param("name", category.name())
                .param("nameKey", nameKey)
                .param("path", category.path().toArray(String[]::new))
                .param("now", now)
                .update() == 1;
    }

    void renameCategory(String categoryId, String name, String nameKey, OffsetDateTime now) {
        jdbc.sql("""
                        UPDATE mercato_catalog.category
                           SET name = :name, name_key = :nameKey, version = version + 1, updated_at = :now
                         WHERE category_id = :categoryId
                        """)
                .param("categoryId", categoryId)
                .param("name", name)
                .param("nameKey", nameKey)
                .param("now", now)
                .update();
    }

    void deleteCategory(String categoryId) {
        jdbc.sql("DELETE FROM mercato_catalog.category WHERE category_id = :categoryId")
                .param("categoryId", categoryId)
                .update();
    }

    /** @return false if the ID is taken */
    boolean insertProduct(
            String productId, String sellerId, String categoryId, String title, String description, String brand,
            OffsetDateTime now) {
        return jdbc.sql("""
                        INSERT INTO mercato_catalog.product
                            (product_id, seller_id, category_id, title, description, brand, status, version,
                             created_at, updated_at)
                        VALUES (:productId, :sellerId, :categoryId, :title, :description, :brand, 'DRAFT', 1,
                                :now, :now)
                        ON CONFLICT (product_id) DO NOTHING
                        """)
                .param("productId", productId)
                .param("sellerId", sellerId)
                .param("categoryId", categoryId)
                .param("title", title)
                .param("description", description)
                .param("brand", brand)
                .param("now", now)
                .update() == 1;
    }

    /** Serializes all changes to a product and its SKUs. */
    boolean lockProduct(String productId) {
        return jdbc.sql("SELECT product_id FROM mercato_catalog.product WHERE product_id = :productId FOR UPDATE")
                .param("productId", productId)
                .query(String.class)
                .optional()
                .isPresent();
    }

    /** The caller must hold the product's lock. */
    void updateDetails(String productId, String categoryId, String title, String description, String brand) {
        jdbc.sql("""
                        UPDATE mercato_catalog.product
                           SET category_id = :categoryId, title = :title, description = :description, brand = :brand
                         WHERE product_id = :productId
                        """)
                .param("productId", productId)
                .param("categoryId", categoryId)
                .param("title", title)
                .param("description", description)
                .param("brand", brand)
                .update();
    }

    /** Deletes first: moving the primary flag row by row would hit its unique index half way. */
    void replaceImages(String productId, List<ProductImage> images) {
        jdbc.sql("DELETE FROM mercato_catalog.product_image WHERE product_id = :productId")
                .param("productId", productId)
                .update();
        for (int i = 0; i < images.size(); i++) {
            jdbc.sql("""
                            INSERT INTO mercato_catalog.product_image (product_id, position, url, is_primary)
                            VALUES (:productId, :position, :url, :primary)
                            """)
                    .param("productId", productId)
                    .param("position", i + 1)
                    .param("url", images.get(i).url())
                    .param("primary", images.get(i).primary())
                    .update();
        }
    }

    /** The caller must hold the product's lock. @return false if the ID is taken */
    boolean insertSku(String productId, String sellerId, int position, NewSku sku, OffsetDateTime now) {
        return jdbc.sql("""
                        INSERT INTO mercato_catalog.sku
                            (sku_id, product_id, position, seller_id, sku_code, attributes, spec_key, image_url,
                             status, price_minor, currency, price_version, created_at, updated_at)
                        VALUES (:skuId, :productId, :position, :sellerId, :skuCode, CAST(:attributes AS jsonb),
                                :specKey, :imageUrl, :status, :priceMinor, :currency, 1, :now, :now)
                        ON CONFLICT (sku_id) DO NOTHING
                        """)
                .param("skuId", sku.skuId())
                .param("productId", productId)
                .param("position", position)
                .param("sellerId", sellerId)
                .param("skuCode", sku.skuCode())
                .param("attributes", json.writeValueAsString(sku.attributes()))
                .param("specKey", SpecKey.of(sku.attributes()))
                .param("imageUrl", sku.imageUrl())
                .param("status", sku.status().name())
                .param("priceMinor", sku.price().amountMinor())
                .param("currency", sku.price().currency())
                .param("now", now)
                .update() == 1;
    }

    /** Whether another SKU of this seller has the code, ignoring case. */
    boolean skuCodeExists(String sellerId, String skuCode, String exceptSkuId) {
        return jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM mercato_catalog.sku
                                        WHERE seller_id = :sellerId AND lower(sku_code) = lower(:skuCode)
                                          AND sku_id <> :except)
                        """)
                .param("sellerId", sellerId)
                .param("skuCode", skuCode)
                .param("except", exceptSkuId)
                .query(Boolean.class)
                .single();
    }

    Optional<String> findProductIdOfSku(String skuId) {
        return jdbc.sql("SELECT product_id FROM mercato_catalog.sku WHERE sku_id = :skuId")
                .param("skuId", skuId)
                .query(String.class)
                .optional();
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

    void updateSku(String skuId, String skuCode, List<SkuAttribute> attributes, String imageUrl, OffsetDateTime now) {
        jdbc.sql("""
                        UPDATE mercato_catalog.sku
                           SET sku_code = :skuCode, attributes = CAST(:attributes AS jsonb), spec_key = :specKey,
                               image_url = :imageUrl, updated_at = :now
                         WHERE sku_id = :skuId
                        """)
                .param("skuId", skuId)
                .param("skuCode", skuCode)
                .param("attributes", json.writeValueAsString(attributes))
                .param("specKey", SpecKey.of(attributes))
                .param("imageUrl", imageUrl)
                .param("now", now)
                .update();
    }

    void updatePrice(String skuId, long priceMinor, String currency, OffsetDateTime now) {
        jdbc.sql("""
                        UPDATE mercato_catalog.sku
                           SET price_minor = :priceMinor, currency = :currency,
                               price_version = price_version + 1, updated_at = :now
                         WHERE sku_id = :skuId
                        """)
                .param("skuId", skuId)
                .param("priceMinor", priceMinor)
                .param("currency", currency)
                .param("now", now)
                .update();
    }

    void updateSkuStatus(String skuId, SkuStatus status, OffsetDateTime now) {
        jdbc.sql("UPDATE mercato_catalog.sku SET status = :status, updated_at = :now WHERE sku_id = :skuId")
                .param("skuId", skuId)
                .param("status", status.name())
                .param("now", now)
                .update();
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

    /**
     * One statement on purpose: version, prices and names must come from the same moment. Images are
     * aggregated in a subquery, as joining them too would multiply the rows.
     */
    List<ProductSnapshot> findProducts(Collection<String> productIds) {
        return jdbc.sql("""
                        SELECT p.product_id, p.version, p.status, p.category_id, c.path, p.title, p.description,
                               p.listed_at, p.seller_id, p.brand,
                               (SELECT jsonb_agg(jsonb_build_object('url', i.url, 'primary', i.is_primary)
                                                 ORDER BY i.position)
                                  FROM mercato_catalog.product_image i
                                 WHERE i.product_id = p.product_id) AS images,
                               %s
                          FROM mercato_catalog.product p
                          JOIN mercato_catalog.category c USING (category_id)
                          LEFT JOIN mercato_catalog.sku s USING (product_id)
                         WHERE p.product_id = ANY (:productIds)
                         ORDER BY p.product_id, s.position
                        """.formatted(SKU_COLUMNS))
                .param("productIds", productIds.toArray(String[]::new))
                .query(this::products);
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

    private List<ProductSnapshot> products(ResultSet rs) throws SQLException {
        List<ProductSnapshot> products = new ArrayList<>();
        List<SkuSnapshot> skus = new ArrayList<>();
        ProductRow current = null;
        while (rs.next()) {
            if (current == null || !current.productId().equals(rs.getString("product_id"))) {
                if (current != null) {
                    products.add(current.snapshot(skus));
                    skus.clear();
                }
                OffsetDateTime listedAt = rs.getObject("listed_at", OffsetDateTime.class);
                String images = rs.getString("images");
                current = new ProductRow(
                        rs.getString("product_id"),
                        rs.getLong("version"),
                        ProductStatus.valueOf(rs.getString("status")),
                        rs.getString("category_id"),
                        strings(rs, "path"),
                        rs.getString("title"),
                        rs.getString("description"),
                        listedAt,
                        rs.getString("seller_id"),
                        rs.getString("brand"),
                        images == null ? List.of() : json.readValue(images, IMAGES));
            }
            if (rs.getString("sku_id") != null) {
                skus.add(sku(rs));
            }
        }
        if (current != null) {
            products.add(current.snapshot(skus));
        }
        return products;
    }

    /** A product row, held until all of its SKU rows have been read. */
    private record ProductRow(
            String productId, long version, ProductStatus status, String categoryId, List<String> categoryPath,
            String title, String description, OffsetDateTime listedAt, String sellerId, String brand,
            List<ProductImage> images) {

        ProductSnapshot snapshot(List<SkuSnapshot> skus) {
            return new ProductSnapshot(
                    productId, version, status, categoryId, categoryPath, title, description,
                    listedAt == null ? null : listedAt.toInstant(), List.copyOf(skus), sellerId, brand, images);
        }
    }

    private SkuSnapshot sku(ResultSet rs) throws SQLException {
        List<SkuAttribute> attributes = json.readValue(rs.getString("attributes"), ATTRIBUTES);
        return new SkuSnapshot(
                rs.getString("sku_id"),
                rs.getString("sku_seller_id"),
                Fields.specName(attributes),
                SkuStatus.valueOf(rs.getString("sku_status")),
                rs.getLong("price_minor"),
                rs.getString("currency"),
                rs.getLong("price_version"),
                rs.getString("sku_code"),
                attributes,
                rs.getString("image_url"));
    }

    private static Category category(ResultSet rs) throws SQLException {
        return new Category(
                rs.getString("category_id"), rs.getString("parent_id"), rs.getString("name"), strings(rs, "path"),
                rs.getLong("version"));
    }

    private static List<String> strings(ResultSet rs, String column) throws SQLException {
        return List.of((String[]) rs.getArray(column).getArray());
    }
}

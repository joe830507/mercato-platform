package io.github.joe830507.mercato.catalog.internal;

import static io.github.joe830507.mercato.catalog.internal.jooq.Tables.CATEGORY;
import static io.github.joe830507.mercato.catalog.internal.jooq.Tables.PRODUCT;
import static io.github.joe830507.mercato.catalog.internal.jooq.Tables.PRODUCT_IMAGE;
import static io.github.joe830507.mercato.catalog.internal.jooq.Tables.SKU;

import io.github.joe830507.mercato.catalog.api.Category;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductImage;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuAttribute;
import io.github.joe830507.mercato.catalog.api.SkuOffer;
import io.github.joe830507.mercato.catalog.api.SkuSnapshot;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.catalog.internal.jooq.tables.records.CategoryRecord;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.impl.DSL;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * SQL for the {@code mercato_catalog} schema. Callers own transactions, validation and time.
 * Lookups treat a malformed ID as unknown without asking the database, which would fail on some of them.
 */
@Repository
class CatalogRepository {

    private static final String SKU_COLUMNS = "s.sku_id, s.seller_id AS sku_seller_id, s.sku_code, s.attributes,"
            + " s.image_url, s.status AS sku_status, s.price_minor, s.currency, s.price_version";

    private static final TypeReference<List<SkuAttribute>> ATTRIBUTES = new TypeReference<>() { };
    private static final TypeReference<List<ProductImage>> IMAGES = new TypeReference<>() { };

    private final JdbcClient jdbc;
    private final DSLContext dsl;
    private final ObjectMapper json;

    CatalogRepository(JdbcClient jdbc, DSLContext dsl, ObjectMapper json) {
        this.jdbc = jdbc;
        this.dsl = dsl;
        this.json = json;
    }

    Optional<Category> findCategory(String categoryId) {
        return Fields.isId(categoryId)
                ? dsl.selectFrom(CATEGORY).where(CATEGORY.CATEGORY_ID.eq(categoryId))
                        .fetchOptional(CatalogRepository::category)
                : Optional.empty();
    }

    /** Lets others attach products to the category meanwhile, but not change it. */
    Optional<Category> lockCategoryShared(String categoryId) {
        return Fields.isId(categoryId)
                ? dsl.selectFrom(CATEGORY).where(CATEGORY.CATEGORY_ID.eq(categoryId)).forShare()
                        .fetchOptional(CatalogRepository::category)
                : Optional.empty();
    }

    Optional<Category> lockCategory(String categoryId) {
        return Fields.isId(categoryId)
                ? dsl.selectFrom(CATEGORY).where(CATEGORY.CATEGORY_ID.eq(categoryId)).forUpdate()
                        .fetchOptional(CatalogRepository::category)
                : Optional.empty();
    }

    List<Category> listCategories() {
        return dsl.selectFrom(CATEGORY)
                .orderBy(DSL.cardinality(CATEGORY.PATH), CATEGORY.CATEGORY_ID)
                .fetch(CatalogRepository::category);
    }

    boolean hasSubcategories(String categoryId) {
        return dsl.fetchExists(CATEGORY, CATEGORY.PARENT_ID.eq(categoryId));
    }

    /** Products in any status. */
    boolean hasProducts(String categoryId) {
        return dsl.fetchExists(PRODUCT, PRODUCT.CATEGORY_ID.eq(categoryId));
    }

    boolean categoryNameExists(String parentId, String nameKey, String exceptCategoryId) {
        return dsl.fetchExists(CATEGORY, CATEGORY.PARENT_ID.isNotDistinctFrom(parentId)
                .and(CATEGORY.NAME_KEY.eq(nameKey))
                .and(CATEGORY.CATEGORY_ID.ne(exceptCategoryId)));
    }

    /** @return false if the ID is taken */
    boolean insertCategory(Category category, String nameKey, OffsetDateTime now) {
        return dsl.insertInto(CATEGORY)
                .set(CATEGORY.CATEGORY_ID, category.categoryId())
                .set(CATEGORY.PARENT_ID, category.parentId())
                .set(CATEGORY.NAME, category.name())
                .set(CATEGORY.NAME_KEY, nameKey)
                .set(CATEGORY.PATH, category.path().toArray(String[]::new))
                .set(CATEGORY.VERSION, 1L)
                .set(CATEGORY.CREATED_AT, now.toInstant())
                .set(CATEGORY.UPDATED_AT, now.toInstant())
                .onConflict(CATEGORY.CATEGORY_ID)
                .doNothing()
                .execute() == 1;
    }

    void renameCategory(String categoryId, String name, String nameKey, OffsetDateTime now) {
        dsl.update(CATEGORY)
                .set(CATEGORY.NAME, name)
                .set(CATEGORY.NAME_KEY, nameKey)
                .set(CATEGORY.VERSION, CATEGORY.VERSION.plus(1))
                .set(CATEGORY.UPDATED_AT, now.toInstant())
                .where(CATEGORY.CATEGORY_ID.eq(categoryId))
                .execute();
    }

    void deleteCategory(String categoryId) {
        dsl.deleteFrom(CATEGORY).where(CATEGORY.CATEGORY_ID.eq(categoryId)).execute();
    }

    /** @return false if the ID is taken */
    boolean insertProduct(
            String productId, String sellerId, String categoryId, String title, String description, String brand,
            OffsetDateTime now) {
        return dsl.insertInto(PRODUCT)
                .set(PRODUCT.PRODUCT_ID, productId)
                .set(PRODUCT.SELLER_ID, sellerId)
                .set(PRODUCT.CATEGORY_ID, categoryId)
                .set(PRODUCT.TITLE, title)
                .set(PRODUCT.DESCRIPTION, description)
                .set(PRODUCT.BRAND, brand)
                .set(PRODUCT.STATUS, ProductStatus.DRAFT)
                .set(PRODUCT.VERSION, 1L)
                .set(PRODUCT.CREATED_AT, now.toInstant())
                .set(PRODUCT.UPDATED_AT, now.toInstant())
                .onConflict(PRODUCT.PRODUCT_ID)
                .doNothing()
                .execute() == 1;
    }

    /** Serializes all changes to a product and its SKUs. */
    boolean lockProduct(String productId) {
        return Fields.isId(productId) && dsl.select(PRODUCT.PRODUCT_ID)
                .from(PRODUCT)
                .where(PRODUCT.PRODUCT_ID.eq(productId))
                .forUpdate()
                .fetchOptional()
                .isPresent();
    }

    /** The caller must hold the product's lock. */
    void updateDetails(String productId, String categoryId, String title, String description, String brand) {
        dsl.update(PRODUCT)
                .set(PRODUCT.CATEGORY_ID, categoryId)
                .set(PRODUCT.TITLE, title)
                .set(PRODUCT.DESCRIPTION, description)
                .set(PRODUCT.BRAND, brand)
                .where(PRODUCT.PRODUCT_ID.eq(productId))
                .execute();
    }

    /** Deletes first: moving the primary flag row by row would hit its unique index half way. */
    void replaceImages(String productId, List<ProductImage> images) {
        dsl.deleteFrom(PRODUCT_IMAGE).where(PRODUCT_IMAGE.PRODUCT_ID.eq(productId)).execute();
        for (int i = 0; i < images.size(); i++) {
            dsl.insertInto(PRODUCT_IMAGE)
                    .set(PRODUCT_IMAGE.PRODUCT_ID, productId)
                    .set(PRODUCT_IMAGE.POSITION, i + 1)
                    .set(PRODUCT_IMAGE.URL, images.get(i).url())
                    .set(PRODUCT_IMAGE.IS_PRIMARY, images.get(i).primary())
                    .execute();
        }
    }

    /** The caller must hold the product's lock. @return false if the ID is taken */
    boolean insertSku(String productId, String sellerId, int position, NewSku sku, OffsetDateTime now) {
        return dsl.insertInto(SKU)
                .set(SKU.SKU_ID, sku.skuId())
                .set(SKU.PRODUCT_ID, productId)
                .set(SKU.POSITION, position)
                .set(SKU.SELLER_ID, sellerId)
                .set(SKU.SKU_CODE, sku.skuCode())
                .set(SKU.ATTRIBUTES, jsonb(sku.attributes()))
                .set(SKU.SPEC_KEY, SpecKey.of(sku.attributes()))
                .set(SKU.IMAGE_URL, sku.imageUrl())
                .set(SKU.STATUS, sku.status())
                .set(SKU.PRICE_MINOR, sku.price().amountMinor())
                .set(SKU.CURRENCY, sku.price().currency())
                .set(SKU.PRICE_VERSION, 1L)
                .set(SKU.CREATED_AT, now.toInstant())
                .set(SKU.UPDATED_AT, now.toInstant())
                .onConflict(SKU.SKU_ID)
                .doNothing()
                .execute() == 1;
    }

    /** Whether another SKU of this seller has the code, ignoring case. */
    boolean skuCodeExists(String sellerId, String skuCode, String exceptSkuId) {
        return dsl.fetchExists(SKU, SKU.SELLER_ID.eq(sellerId)
                .and(DSL.lower(SKU.SKU_CODE).eq(DSL.lower(DSL.val(skuCode, SKU.SKU_CODE))))
                .and(SKU.SKU_ID.ne(exceptSkuId)));
    }

    Optional<String> findProductIdOfSku(String skuId) {
        return Fields.isId(skuId)
                ? dsl.select(SKU.PRODUCT_ID).from(SKU).where(SKU.SKU_ID.eq(skuId)).fetchOptional(SKU.PRODUCT_ID)
                : Optional.empty();
    }

    void updateStatus(String productId, ProductStatus status, OffsetDateTime now) {
        var update = dsl.update(PRODUCT).set(PRODUCT.STATUS, status);
        if (status == ProductStatus.ACTIVE) {
            update = update.set(PRODUCT.LISTED_AT, now.toInstant());
        }
        update.where(PRODUCT.PRODUCT_ID.eq(productId)).execute();
    }

    void updateSku(String skuId, String skuCode, List<SkuAttribute> attributes, String imageUrl, OffsetDateTime now) {
        dsl.update(SKU)
                .set(SKU.SKU_CODE, skuCode)
                .set(SKU.ATTRIBUTES, jsonb(attributes))
                .set(SKU.SPEC_KEY, SpecKey.of(attributes))
                .set(SKU.IMAGE_URL, imageUrl)
                .set(SKU.UPDATED_AT, now.toInstant())
                .where(SKU.SKU_ID.eq(skuId))
                .execute();
    }

    void updatePrice(String skuId, long priceMinor, String currency, OffsetDateTime now) {
        dsl.update(SKU)
                .set(SKU.PRICE_MINOR, priceMinor)
                .set(SKU.CURRENCY, currency)
                .set(SKU.PRICE_VERSION, SKU.PRICE_VERSION.plus(1))
                .set(SKU.UPDATED_AT, now.toInstant())
                .where(SKU.SKU_ID.eq(skuId))
                .execute();
    }

    void updateSkuStatus(String skuId, SkuStatus status, OffsetDateTime now) {
        dsl.update(SKU)
                .set(SKU.STATUS, status)
                .set(SKU.UPDATED_AT, now.toInstant())
                .where(SKU.SKU_ID.eq(skuId))
                .execute();
    }

    void incrementVersion(String productId, OffsetDateTime now) {
        dsl.update(PRODUCT)
                .set(PRODUCT.VERSION, PRODUCT.VERSION.plus(1))
                .set(PRODUCT.UPDATED_AT, now.toInstant())
                .where(PRODUCT.PRODUCT_ID.eq(productId))
                .execute();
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
                .param("productIds", ids(productIds))
                .query(this::products);
    }

    List<String> listProductIds(String afterProductId, int limit) {
        return dsl.select(PRODUCT.PRODUCT_ID)
                .from(PRODUCT)
                .where(PRODUCT.PRODUCT_ID.gt(afterProductId))
                .orderBy(PRODUCT.PRODUCT_ID)
                .limit(limit)
                .fetch(PRODUCT.PRODUCT_ID);
    }

    /** When a product and each of its SKUs were created and last changed, which snapshots do not carry. */
    record Timestamps(Instant createdAt, Instant updatedAt, Map<String, Timestamps> skus) {
    }

    /** The product must exist. The caller's transaction decides whether this matches an earlier read. */
    Timestamps findTimestamps(String productId) {
        Map<String, Timestamps> skus = dsl.select(SKU.SKU_ID, SKU.CREATED_AT, SKU.UPDATED_AT)
                .from(SKU)
                .where(SKU.PRODUCT_ID.eq(productId))
                .fetchMap(SKU.SKU_ID, row -> new Timestamps(row.value2(), row.value3(), Map.of()));
        return dsl.select(PRODUCT.CREATED_AT, PRODUCT.UPDATED_AT)
                .from(PRODUCT)
                .where(PRODUCT.PRODUCT_ID.eq(productId))
                .fetchSingle(row -> new Timestamps(row.value1(), row.value2(), skus));
    }

    /**
     * @param status, categoryId, skuCode filters; {@code null} for no condition
     * @param categoryId also matches the products of its subcategories
     * @param skuCode matches a whole code of any SKU, ignoring case
     */
    record ProductFilter(ProductStatus status, String categoryId, String skuCode) {
    }

    /** The place of a product in the list, which is newest first. */
    record ListPosition(Instant createdAt, String productId) {
    }

    /** Price range and currency are those of the active SKUs; {@code null} without any. */
    record ProductSummary(
            String productId, String title, ProductStatus status, String categoryId, String brand,
            String primaryImageUrl, int skuCount, Long minPriceMinor, Long maxPriceMinor, String currency,
            long version, Instant createdAt) {
    }

    /** One statement, so that each summary is of one moment. */
    List<ProductSummary> listProducts(ProductFilter filter, ListPosition after, int limit) {
        Condition condition = DSL.noCondition();
        if (filter.status() != null) {
            condition = condition.and(PRODUCT.STATUS.eq(filter.status()));
        }
        if (filter.categoryId() != null) {
            if (!Fields.isId(filter.categoryId())) {
                return List.of();
            }
            condition = condition.and(PRODUCT.CATEGORY_ID.in(DSL.select(CATEGORY.CATEGORY_ID)
                    .from(CATEGORY)
                    .where(CATEGORY.PATH.contains(new String[] {filter.categoryId()}))));
        }
        if (filter.skuCode() != null) {
            condition = condition.and(DSL.exists(DSL.selectOne()
                    .from(SKU)
                    .where(SKU.PRODUCT_ID.eq(PRODUCT.PRODUCT_ID))
                    .and(DSL.lower(SKU.SKU_CODE).eq(DSL.lower(DSL.val(filter.skuCode(), SKU.SKU_CODE))))));
        }
        if (after != null) {
            condition = condition.and(PRODUCT.CREATED_AT.lt(after.createdAt())
                    .or(PRODUCT.CREATED_AT.eq(after.createdAt()).and(PRODUCT.PRODUCT_ID.gt(after.productId()))));
        }
        var active = SKU.PRODUCT_ID.eq(PRODUCT.PRODUCT_ID).and(SKU.STATUS.eq(SkuStatus.ACTIVE));
        var primaryImageUrl = DSL.field(DSL.select(PRODUCT_IMAGE.URL)
                .from(PRODUCT_IMAGE)
                .where(PRODUCT_IMAGE.PRODUCT_ID.eq(PRODUCT.PRODUCT_ID))
                .and(PRODUCT_IMAGE.IS_PRIMARY.isTrue()));
        var skuCount = DSL.field(DSL.selectCount().from(SKU).where(SKU.PRODUCT_ID.eq(PRODUCT.PRODUCT_ID)));
        var minPrice = DSL.field(DSL.select(DSL.min(SKU.PRICE_MINOR)).from(SKU).where(active));
        var maxPrice = DSL.field(DSL.select(DSL.max(SKU.PRICE_MINOR)).from(SKU).where(active));
        var currency = DSL.field(DSL.select(DSL.max(SKU.CURRENCY)).from(SKU).where(active));
        return dsl.select(PRODUCT.PRODUCT_ID, PRODUCT.TITLE, PRODUCT.STATUS, PRODUCT.CATEGORY_ID, PRODUCT.BRAND,
                        primaryImageUrl, skuCount, minPrice, maxPrice, currency, PRODUCT.VERSION, PRODUCT.CREATED_AT)
                .from(PRODUCT)
                .where(condition)
                .orderBy(PRODUCT.CREATED_AT.desc(), PRODUCT.PRODUCT_ID)
                .limit(limit)
                .fetch(row -> new ProductSummary(
                        row.value1(), row.value2(), row.value3(), row.value4(), row.value5(), row.value6(),
                        row.value7(), row.value8(), row.value9(), row.value10(), row.value11(), row.value12()));
    }

    List<SkuOffer> findSkus(Collection<String> skuIds) {
        return jdbc.sql("""
                        SELECT p.product_id, p.title, p.status, %s
                          FROM mercato_catalog.sku s
                          JOIN mercato_catalog.product p USING (product_id)
                         WHERE s.sku_id = ANY (:skuIds)
                         ORDER BY s.sku_id
                        """.formatted(SKU_COLUMNS))
                .param("skuIds", ids(skuIds))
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

    private static Category category(CategoryRecord row) {
        return new Category(
                row.getCategoryId(), row.getParentId(), row.getName(), List.of(row.getPath()), row.getVersion());
    }

    private static String[] ids(Collection<String> ids) {
        return ids.stream().filter(Fields::isId).toArray(String[]::new);
    }

    private JSONB jsonb(List<SkuAttribute> attributes) {
        return JSONB.valueOf(json.writeValueAsString(attributes));
    }

    private static List<String> strings(ResultSet rs, String column) throws SQLException {
        return List.of((String[]) rs.getArray(column).getArray());
    }
}

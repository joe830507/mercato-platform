package io.github.joe830507.mercato.search.internal;

import static io.github.joe830507.mercato.search.internal.jooq.Tables.PRODUCT_INDEX;

import io.github.joe830507.mercato.catalog.api.CatalogText;
import io.github.joe830507.mercato.catalog.api.ProductImage;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.SkuSnapshot;
import io.github.joe830507.mercato.search.api.ProductHit;
import io.github.joe830507.mercato.search.api.ProductSort;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for the {@code mercato_search} schema. Callers own transactions and validation. */
@Repository
class ProductIndexRepository {

    /**
     * @param keyword normalized; empty for none
     * @param termCategories for each term, the categories whose name contains it
     * @param brandKey {@link CatalogText#normalize normalized}, or {@code null} for any brand
     */
    record Criteria(
            String keyword, List<List<String>> termCategories, String categoryId, String brandKey,
            Long minPriceMinor, Long maxPriceMinor, ProductSort sort, SearchCursor after, int limit) {

        List<String> terms() {
            return SearchText.terms(keyword);
        }
    }

    record Statement(String sql, Map<String, Object> params) {
    }

    record Row(
            String productId, String categoryId, String title, String brand, String primaryImageUrl,
            long minPriceMinor, long maxPriceMinor, String currency, List<String> activeSkuIds,
            int rank, long sortKey) {

        ProductHit hit(Set<String> inStockSkuIds) {
            return new ProductHit(productId, categoryId, title, brand, primaryImageUrl, minPriceMinor, maxPriceMinor,
                    currency, activeSkuIds.stream().anyMatch(inStockSkuIds::contains));
        }
    }

    private final JdbcClient jdbc;

    private final DSLContext dsl;

    ProductIndexRepository(JdbcClient jdbc, DSLContext dsl) {
        this.jdbc = jdbc;
        this.dsl = dsl;
    }

    /** Writes the product unless the index already has this version or a newer one. */
    boolean upsertIfNewer(ProductSnapshot product) {
        List<SkuSnapshot> skus = product.listedSkus();
        String brand = product.brand() == null || CatalogText.trim(product.brand()).isEmpty() ? null : product.brand();
        String base = brand == null ? product.title() : product.title() + " " + brand;
        String text = SearchText.normalize(Stream.concat(Stream.of(base), skus.stream().map(SkuSnapshot::specName))
                .collect(Collectors.joining(" ")));
        List<Long> prices = skus.stream().map(SkuSnapshot::priceMinor).distinct().sorted().toList();
        return dsl.insertInto(PRODUCT_INDEX)
                .set(PRODUCT_INDEX.PRODUCT_ID, product.productId())
                .set(PRODUCT_INDEX.VERSION, product.version())
                .set(PRODUCT_INDEX.VISIBLE, !skus.isEmpty())
                .set(PRODUCT_INDEX.TITLE, product.title())
                .set(PRODUCT_INDEX.BRAND, brand)
                .set(PRODUCT_INDEX.BRAND_KEY, brand == null ? null : CatalogText.normalize(brand))
                .set(PRODUCT_INDEX.PRIMARY_IMAGE_URL, product.images().stream()
                        .filter(ProductImage::primary).map(ProductImage::url).findFirst().orElse(null))
                .set(PRODUCT_INDEX.CATEGORY_ID, product.categoryId())
                .set(PRODUCT_INDEX.CATEGORY_PATH, product.categoryPath().toArray(String[]::new))
                .set(PRODUCT_INDEX.CURRENCY, skus.isEmpty() ? null : skus.getFirst().currency())
                .set(PRODUCT_INDEX.MIN_PRICE_MINOR, prices.isEmpty() ? null : prices.getFirst())
                .set(PRODUCT_INDEX.MAX_PRICE_MINOR, prices.isEmpty() ? null : prices.getLast())
                .set(PRODUCT_INDEX.SKU_PRICES, prices.toArray(Long[]::new))
                .set(PRODUCT_INDEX.ACTIVE_SKU_IDS, skus.stream().map(SkuSnapshot::skuId).toArray(String[]::new))
                .set(PRODUCT_INDEX.LISTED_AT, product.listedAt())
                .set(PRODUCT_INDEX.TITLE_TEXT, SearchText.normalize(product.title()))
                .set(PRODUCT_INDEX.BASE_TEXT, SearchText.normalize(base))
                .set(PRODUCT_INDEX.SEARCH_TEXT, text)
                .set(PRODUCT_INDEX.TOKENS, SearchText.indexTokens(text).toArray(String[]::new))
                .onConflict(PRODUCT_INDEX.PRODUCT_ID)
                .doUpdate()
                .setAllToExcluded()
                .where(PRODUCT_INDEX.VERSION.lt(DSL.excluded(PRODUCT_INDEX.VERSION)))
                .execute() == 1;
    }

    /** One rebuild at a time; released when the transaction ends. */
    void lockRebuild() {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('mercato_search.rebuild', 0))")
                .query((rs, row) -> row)
                .single();
    }

    /** @param upTo inclusive, or {@code null} for no upper bound */
    List<String> deleteRange(String after, String upTo) {
        return dsl.deleteFrom(PRODUCT_INDEX)
                .where(PRODUCT_INDEX.PRODUCT_ID.gt(after))
                .and(upTo == null ? DSL.noCondition() : PRODUCT_INDEX.PRODUCT_ID.le(upTo))
                .returningResult(PRODUCT_INDEX.PRODUCT_ID)
                .fetch(PRODUCT_INDEX.PRODUCT_ID);
    }

    List<Row> search(Criteria criteria) {
        // Conditions differ wildly in selectivity. A cached generic plan would ignore their values and
        // could walk a whole sort index looking for a rare word.
        jdbc.sql("SET LOCAL plan_cache_mode = force_custom_plan").update();
        Statement statement = searchStatement(criteria);
        return jdbc.sql(statement.sql())
                .params(statement.params())
                .query((rs, row) -> new Row(
                        rs.getString("product_id"),
                        rs.getString("category_id"),
                        rs.getString("title"),
                        rs.getString("brand"),
                        rs.getString("primary_image_url"),
                        rs.getLong("min_price_minor"),
                        rs.getLong("max_price_minor"),
                        rs.getString("currency"),
                        List.of((String[]) rs.getArray("active_sku_ids").getArray()),
                        rs.getInt("rank"),
                        isByPrice(criteria.sort())
                                ? rs.getLong("min_price_minor")
                                : toMicros(rs.getObject("listed_at", OffsetDateTime.class).toInstant())))
                .list();
    }

    static Statement searchStatement(Criteria criteria) {
        Map<String, Object> params = new HashMap<>();
        List<String> terms = criteria.terms();
        // Where a term is found through the name of a category.
        String[] inCategory = new String[terms.size()];
        for (int i = 0; i < terms.size(); i++) {
            params.put("term" + i, terms.get(i));
            List<String> categories = criteria.termCategories().get(i);
            if (!categories.isEmpty()) {
                inCategory[i] = "category_path && CAST(:categories" + i + " AS text[])";
                params.put("categories" + i, categories.toArray(String[]::new));
            }
        }
        StringBuilder sql = new StringBuilder("""
                SELECT product_id, category_id, title, brand, primary_image_url, min_price_minor, max_price_minor,
                       currency, active_sku_ids, listed_at, %s AS rank
                  FROM mercato_search.product_index
                 WHERE visible
                """.formatted(criteria.sort() == ProductSort.RELEVANCE
                ? rank(criteria.keyword(), inCategory, params) : "0"));

        for (int i = 0; i < terms.size(); i++) {
            String inProduct = "tokens @> CAST(:tokens" + i + " AS text[])";
            params.put("tokens" + i, SearchText.queryTokens(List.of(terms.get(i))).toArray(String[]::new));
            if (!SearchText.isProvenByTokens(terms.get(i))) {
                inProduct += " AND strpos(search_text, :term" + i + ") > 0";
            }
            sql.append("   AND ")
                    .append(inCategory[i] == null ? inProduct : "((" + inProduct + ") OR " + inCategory[i] + ")")
                    .append('\n');
        }
        if (criteria.categoryId() != null) {
            sql.append("   AND category_path @> CAST(:categoryPath AS text[])\n");
            params.put("categoryPath", new String[] {criteria.categoryId()});
        }
        if (criteria.brandKey() != null) {
            sql.append("   AND brand_key = :brandKey\n");
            params.put("brandKey", criteria.brandKey());
        }
        if (criteria.minPriceMinor() != null) {
            sql.append("   AND max_price_minor >= :minPrice\n");
            params.put("minPrice", criteria.minPriceMinor());
        }
        if (criteria.maxPriceMinor() != null) {
            sql.append("   AND min_price_minor <= :maxPrice\n");
            params.put("maxPrice", criteria.maxPriceMinor());
        }
        if (criteria.minPriceMinor() != null && criteria.maxPriceMinor() != null) {
            // The range may fall into a gap between two SKU prices.
            sql.append("   AND EXISTS (SELECT 1 FROM unnest(sku_prices) price")
                    .append(" WHERE price BETWEEN :minPrice AND :maxPrice)\n");
        }
        if (!terms.isEmpty()) {
            // Keeps the planner from reading products in sort order until enough of them happen to match:
            // fast if matches are spread evenly, but close to a full scan if they are all at the far end.
            sql.append("OFFSET 0\n");
        }
        return page(criteria, sql.toString(), params);
    }

    /** Adds the order, and the part of it that comes after the cursor. */
    private static Statement page(Criteria criteria, String matches, Map<String, Object> params) {
        String after;
        String order;
        switch (criteria.sort()) {
            case RELEVANCE -> {
                after = "rank <= :rank AND (rank < :rank OR listed_at < :key OR (listed_at = :key AND product_id > :id))";
                order = "rank DESC, listed_at DESC, product_id";
            }
            case NEWEST -> {
                after = "listed_at <= :key AND (listed_at < :key OR product_id > :id)";
                order = "listed_at DESC, product_id";
            }
            case PRICE_ASC -> {
                after = "(min_price_minor, product_id) > (:key, :id)";
                order = "min_price_minor, product_id";
            }
            case PRICE_DESC -> {
                after = "min_price_minor <= :key AND (min_price_minor < :key OR product_id > :id)";
                order = "min_price_minor DESC, product_id";
            }
            default -> throw new IllegalStateException("Unsupported sort: " + criteria.sort());
        }
        SearchCursor cursor = criteria.after();
        if (cursor != null) {
            params.put("rank", cursor.rank());
            params.put("key", isByPrice(criteria.sort()) ? (Object) cursor.sortKey() : fromMicros(cursor.sortKey()));
            params.put("id", cursor.productId());
        }
        params.put("limit", criteria.limit());
        return new Statement("SELECT * FROM (\n" + matches + ") matches\n"
                + (cursor == null ? "" : " WHERE " + after + "\n")
                + " ORDER BY " + order + "\n LIMIT :limit", params);
    }

    /**
     * 3 for a title equal to the keyword, 2 for a title with every term, 1 when title, brand and category
     * names together have every term, and 0 when a SKU value is needed.
     */
    private static String rank(String keyword, String[] inCategory, Map<String, Object> params) {
        if (inCategory.length == 0) {
            return "0";
        }
        params.put("keyword", keyword);
        List<String> inTitle = new ArrayList<>();
        List<String> beyondSkus = new ArrayList<>();
        for (int i = 0; i < inCategory.length; i++) {
            inTitle.add("strpos(title_text, :term" + i + ") > 0");
            String inBase = "strpos(base_text, :term" + i + ") > 0";
            beyondSkus.add(inCategory[i] == null ? inBase : "(" + inBase + " OR " + inCategory[i] + ")");
        }
        return """
                CASE WHEN title_text = :keyword THEN 3
                            WHEN %s THEN 2
                            WHEN %s THEN 1
                            ELSE 0 END""".formatted(String.join(" AND ", inTitle), String.join(" AND ", beyondSkus));
    }

    private static boolean isByPrice(ProductSort sort) {
        return sort == ProductSort.PRICE_ASC || sort == ProductSort.PRICE_DESC;
    }

    private static long toMicros(Instant instant) {
        return ChronoUnit.MICROS.between(Instant.EPOCH, instant);
    }

    private static OffsetDateTime fromMicros(long micros) {
        return Instant.EPOCH.plus(micros, ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }
}

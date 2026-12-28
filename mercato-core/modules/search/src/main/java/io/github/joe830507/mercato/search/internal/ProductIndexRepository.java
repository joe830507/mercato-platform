package io.github.joe830507.mercato.search.internal;

import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.SkuSnapshot;
import io.github.joe830507.mercato.search.api.ProductHit;
import io.github.joe830507.mercato.search.api.ProductSort;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** SQL for the {@code mercato_search} schema. Callers own transactions and validation. */
@Repository
class ProductIndexRepository {

    /** @param keyword normalized; empty for none */
    record Criteria(
            String keyword, String categoryId, Long minPriceMinor, Long maxPriceMinor,
            ProductSort sort, SearchCursor after, int limit) {

        List<String> terms() {
            return SearchText.terms(keyword);
        }
    }

    record Statement(String sql, Map<String, Object> params) {
    }

    record Row(ProductHit hit, int rank, long sortKey) {
    }

    private final JdbcClient jdbc;

    ProductIndexRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** Writes the product unless the index already has this version or a newer one. */
    boolean upsertIfNewer(ProductSnapshot product) {
        List<SkuSnapshot> skus = product.listedSkus();
        String text = SearchText.normalize(
                Stream.concat(Stream.of(product.title()), skus.stream().map(SkuSnapshot::specName))
                        .collect(Collectors.joining(" ")));
        List<Long> prices = skus.stream().map(SkuSnapshot::priceMinor).distinct().sorted().toList();
        return jdbc.sql("""
                        INSERT INTO mercato_search.product_index AS current
                            (product_id, version, visible, title, category_id, category_path, currency,
                             min_price_minor, max_price_minor, sku_prices, listed_at, title_text, search_text, tokens)
                        VALUES (:productId, :version, :visible, :title, :categoryId, :categoryPath, :currency,
                                :minPrice, :maxPrice, :prices, :listedAt, :titleText, :text, :tokens)
                        ON CONFLICT (product_id) DO UPDATE
                           SET version = EXCLUDED.version,
                               visible = EXCLUDED.visible,
                               title = EXCLUDED.title,
                               category_id = EXCLUDED.category_id,
                               category_path = EXCLUDED.category_path,
                               currency = EXCLUDED.currency,
                               min_price_minor = EXCLUDED.min_price_minor,
                               max_price_minor = EXCLUDED.max_price_minor,
                               sku_prices = EXCLUDED.sku_prices,
                               listed_at = EXCLUDED.listed_at,
                               title_text = EXCLUDED.title_text,
                               search_text = EXCLUDED.search_text,
                               tokens = EXCLUDED.tokens
                         WHERE current.version < EXCLUDED.version
                        """)
                .param("productId", product.productId())
                .param("version", product.version())
                .param("visible", !skus.isEmpty())
                .param("title", product.title())
                .param("categoryId", product.categoryId())
                .param("categoryPath", product.categoryPath().toArray(String[]::new))
                .param("currency", skus.isEmpty() ? null : skus.getFirst().currency())
                .param("minPrice", prices.isEmpty() ? null : prices.getFirst())
                .param("maxPrice", prices.isEmpty() ? null : prices.getLast())
                .param("prices", prices.toArray(Long[]::new))
                .param("listedAt", product.listedAt() == null ? null : product.listedAt().atOffset(ZoneOffset.UTC))
                .param("titleText", SearchText.normalize(product.title()))
                .param("text", text)
                .param("tokens", SearchText.indexTokens(text).toArray(String[]::new))
                .update() == 1;
    }

    /** One rebuild at a time; released when the transaction ends. */
    void lockRebuild() {
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended('mercato_search.rebuild', 0))")
                .query((rs, row) -> row)
                .single();
    }

    /** @param upTo inclusive, or {@code null} for no upper bound */
    List<String> deleteRange(String after, String upTo) {
        return jdbc.sql("""
                        DELETE FROM mercato_search.product_index
                         WHERE product_id > :after
                           AND (CAST(:upTo AS text) IS NULL OR product_id <= :upTo)
                        RETURNING product_id
                        """)
                .param("after", after)
                .param("upTo", upTo)
                .query(String.class)
                .list();
    }

    List<Row> search(Criteria criteria) {
        // Conditions differ wildly in selectivity. A cached generic plan would ignore their values and
        // could walk a whole sort index looking for a rare word.
        jdbc.sql("SET LOCAL plan_cache_mode = force_custom_plan").update();
        Statement statement = searchStatement(criteria);
        return jdbc.sql(statement.sql())
                .params(statement.params())
                .query((rs, row) -> new Row(
                        new ProductHit(
                                rs.getString("product_id"),
                                rs.getString("category_id"),
                                rs.getString("title"),
                                rs.getLong("min_price_minor"),
                                rs.getLong("max_price_minor"),
                                rs.getString("currency")),
                        rs.getInt("rank"),
                        isByPrice(criteria.sort())
                                ? rs.getLong("min_price_minor")
                                : toMicros(rs.getObject("listed_at", OffsetDateTime.class).toInstant())))
                .list();
    }

    static Statement searchStatement(Criteria criteria) {
        Map<String, Object> params = new HashMap<>();
        StringBuilder sql = new StringBuilder("""
                SELECT product_id, category_id, title, min_price_minor, max_price_minor, currency, listed_at,
                       %s AS rank
                  FROM mercato_search.product_index
                 WHERE visible
                """.formatted(criteria.sort() == ProductSort.RELEVANCE ? rank(criteria.keyword(), criteria.terms(), params) : "0"));

        if (!criteria.terms().isEmpty()) {
            sql.append("   AND tokens @> CAST(:tokens AS text[])\n");
            params.put("tokens", SearchText.queryTokens(criteria.terms()).toArray(String[]::new));
            for (int i = 0; i < criteria.terms().size(); i++) {
                if (!SearchText.isProvenByTokens(criteria.terms().get(i))) {
                    sql.append("   AND strpos(search_text, :term").append(i).append(") > 0\n");
                    params.put("term" + i, criteria.terms().get(i));
                }
            }
        }
        if (criteria.categoryId() != null) {
            sql.append("   AND category_path @> CAST(:categoryPath AS text[])\n");
            params.put("categoryPath", new String[] {criteria.categoryId()});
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
        if (!criteria.terms().isEmpty()) {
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

    private static String rank(String keyword, List<String> terms, Map<String, Object> params) {
        params.put("keyword", keyword);
        StringBuilder allTerms = new StringBuilder();
        for (int i = 0; i < terms.size(); i++) {
            allTerms.append(i == 0 ? "" : " AND ").append("strpos(title_text, :term").append(i).append(") > 0");
            params.put("term" + i, terms.get(i));
        }
        return """
                CASE WHEN title_text = :keyword THEN 2
                            WHEN %s THEN 1
                            ELSE 0 END""".formatted(allTerms);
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

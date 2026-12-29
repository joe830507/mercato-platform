package io.github.joe830507.mercato.catalog.internal;

import io.github.joe830507.mercato.catalog.api.ProductStatus;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.simple.JdbcClient;

/** The same query as {@link JooqProductQueries#list}, to compare the two. */
class JdbcProductQueries {

    private final JdbcClient jdbc;

    JdbcProductQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<AdminProductListItem> list(AdminProductListItem.Filter filter, int pageSize) {
        Map<String, Object> params = new HashMap<>();
        return jdbc.sql(listSql(filter, pageSize, params)).params(params)
                .query((rs, row) -> new AdminProductListItem(
                        rs.getString("product_id"), rs.getString("title"),
                        ProductStatus.valueOf(rs.getString("status")), rs.getString("category_id"),
                        rs.getObject("created_at", OffsetDateTime.class).toInstant(), rs.getInt("sku_count"),
                        rs.getObject("min_price", Long.class), rs.getObject("max_price", Long.class)))
                .list();
    }

    String listSql(AdminProductListItem.Filter filter, int pageSize, Map<String, Object> params) {
        List<String> where = new ArrayList<>(List.of("TRUE"));
        if (filter.status() != null) {
            where.add("status = :status");
            params.put("status", filter.status().name());
        }
        if (filter.categoryId() != null) {
            where.add("category_id IN (SELECT category_id FROM mercato_catalog.category WHERE path @> ARRAY[:category]::text[])");
            params.put("category", filter.categoryId());
        }
        if (filter.after() != null) {
            where.add("created_at <= :createdAt AND (created_at < :createdAt OR product_id > :productId)");
            params.put("createdAt", filter.after().createdAt().atOffset(ZoneOffset.UTC));
            params.put("productId", filter.after().productId());
        }
        params.put("limit", pageSize + 1);
        return """
                SELECT p.product_id, p.title, p.status, p.category_id, p.created_at, s.*
                  FROM (SELECT * FROM mercato_catalog.product WHERE %s
                         ORDER BY created_at DESC, product_id LIMIT :limit) p
                 CROSS JOIN LATERAL (
                       SELECT count(*) AS sku_count,
                              min(price_minor) FILTER (WHERE status = 'ACTIVE') AS min_price,
                              max(price_minor) FILTER (WHERE status = 'ACTIVE') AS max_price
                         FROM mercato_catalog.sku WHERE product_id = p.product_id) s
                 ORDER BY p.created_at DESC, p.product_id
                """.formatted(String.join(" AND ", where));
    }
}

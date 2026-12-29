package io.github.joe830507.mercato.catalog.internal;

import static io.github.joe830507.mercato.catalog.internal.jooq.Tables.CATEGORY;
import static io.github.joe830507.mercato.catalog.internal.jooq.Tables.PRODUCT;
import static io.github.joe830507.mercato.catalog.internal.jooq.Tables.SKU;
import static org.jooq.Records.mapping;
import static org.jooq.impl.DSL.count;
import static org.jooq.impl.DSL.lateral;
import static org.jooq.impl.DSL.max;
import static org.jooq.impl.DSL.min;
import static org.jooq.impl.DSL.noCondition;
import static org.jooq.impl.DSL.select;

import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jooq.DSLContext;
import org.jooq.Record8;
import org.jooq.ResultQuery;
import org.springframework.stereotype.Repository;

/** jOOQ proof of concept. Nothing in production calls it. */
@Repository
class JooqProductQueries {

    private final DSLContext dsl;

    JooqProductQueries(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** @return up to {@code pageSize + 1} rows; the extra one means there is a next page */
    List<AdminProductListItem> list(AdminProductListItem.Filter filter, int pageSize) {
        return listQuery(filter, pageSize).fetch(mapping(AdminProductListItem::new));
    }

    ResultQuery<Record8<String, String, ProductStatus, String, Instant, Integer, Long, Long>>
            listQuery(AdminProductListItem.Filter filter, int pageSize) {
        var where = noCondition();
        if (filter.status() != null) {
            where = where.and(PRODUCT.STATUS.eq(filter.status()));
        }
        if (filter.categoryId() != null) {
            where = where.and(PRODUCT.CATEGORY_ID.in(select(CATEGORY.CATEGORY_ID).from(CATEGORY)
                    .where(CATEGORY.PATH.contains(new String[] {filter.categoryId()}))));
        }
        if (filter.after() != null) {
            where = where.and(PRODUCT.CREATED_AT.le(filter.after().createdAt()))
                    .and(PRODUCT.CREATED_AT.lt(filter.after().createdAt())
                            .or(PRODUCT.PRODUCT_ID.gt(filter.after().productId())));
        }
        // Page first, so that SKUs are only aggregated for the rows returned.
        var p = PRODUCT.as("p");
        var page = dsl.selectFrom(PRODUCT).where(where)
                .orderBy(PRODUCT.CREATED_AT.desc(), PRODUCT.PRODUCT_ID.asc())
                .limit(pageSize + 1).asTable(p);
        var active = SKU.STATUS.eq(SkuStatus.ACTIVE);
        var skuCount = count().as("sku_count");
        var minPrice = min(SKU.PRICE_MINOR).filterWhere(active).as("min_price");
        var maxPrice = max(SKU.PRICE_MINOR).filterWhere(active).as("max_price");
        var s = lateral(select(skuCount, minPrice, maxPrice).from(SKU).where(SKU.PRODUCT_ID.eq(p.PRODUCT_ID)))
                .as("s");
        return dsl.select(p.PRODUCT_ID, p.TITLE, p.STATUS, p.CATEGORY_ID, p.CREATED_AT,
                        s.field(skuCount), s.field(minPrice), s.field(maxPrice))
                .from(page).crossJoin(s)
                .orderBy(p.CREATED_AT.desc(), p.PRODUCT_ID.asc());
    }

    Optional<ProductStatus> lockProduct(String productId) {
        return dsl.select(PRODUCT.STATUS).from(PRODUCT).where(PRODUCT.PRODUCT_ID.eq(productId))
                .forUpdate().fetchOptional(PRODUCT.STATUS);
    }

    /** Keeps the category from being changed while products are attached to it, without blocking other readers. */
    boolean shareLockCategory(String categoryId) {
        return dsl.select(CATEGORY.CATEGORY_ID).from(CATEGORY).where(CATEGORY.CATEGORY_ID.eq(categoryId))
                .forShare().fetchOptional().isPresent();
    }
}

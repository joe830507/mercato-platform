package io.github.joe830507.mercato.catalog.internal;

import static io.github.joe830507.mercato.catalog.internal.jooq.Tables.CATEGORY;
import static io.github.joe830507.mercato.catalog.internal.jooq.Tables.PRODUCT;
import static io.github.joe830507.mercato.catalog.internal.jooq.Tables.SKU;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.zaxxer.hikari.HikariDataSource;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.catalog.internal.AdminProductListItem.Cursor;
import io.github.joe830507.mercato.catalog.internal.AdminProductListItem.Filter;
import io.github.joe830507.mercato.catalog.internal.jooq.Keys;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.jooq.impl.SQLDataType;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.jooq.autoconfigure.JooqAutoConfiguration;
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Uses Spring Boot's own auto-configuration, so transactions and exceptions behave as in the application. */
class JooqPocTest {

    private static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();
    private static final Instant BASE = Instant.parse("2026-01-02T03:04:05.123456Z");
    private static final int PRODUCTS = 20_000;

    private static HikariDataSource dataSource;
    private static AnnotationConfigApplicationContext context;
    private static DSLContext dsl;
    private static JdbcClient jdbc;
    private static JooqProductQueries jooqQueries;
    private static JdbcProductQueries jdbcQueries;
    private static TransactionTemplate transaction;
    private static TransactionTemplate otherTransaction;

    @BeforeAll
    static void start() {
        POSTGRES.start();
        dataSource = new HikariDataSource();
        dataSource.setJdbcUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());
        Flyway.configure().dataSource(dataSource).schemas("mercato_catalog")
                .locations("classpath:db/migration/catalog").load().migrate();

        context = new AnnotationConfigApplicationContext();
        context.registerBean(HikariDataSource.class, () -> dataSource);
        context.register(AutoConfigurations.getClasses(AutoConfigurations.of(
                DataSourceTransactionManagerAutoConfiguration.class, TransactionAutoConfiguration.class,
                JooqAutoConfiguration.class)));
        context.refresh();

        dsl = context.getBean(DSLContext.class);
        jdbc = JdbcClient.create(dataSource);
        jooqQueries = new JooqProductQueries(dsl);
        jdbcQueries = new JdbcProductQueries(jdbc);
        PlatformTransactionManager manager = context.getBean(PlatformTransactionManager.class);
        transaction = new TransactionTemplate(manager);
        otherTransaction = new TransactionTemplate(manager);
        otherTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        seed();
    }

    @AfterAll
    static void stop() {
        context.close();
        dataSource.close();
        POSTGRES.stop();
    }

    /** 1 root, 10 children, 100 grandchildren; groups of 7 products share created_at; every 10th has no ACTIVE SKU. */
    private static void seed() {
        jdbc.sql("""
                INSERT INTO mercato_catalog.category VALUES ('c', NULL, 'c', ARRAY['c'], now());
                INSERT INTO mercato_catalog.category
                SELECT 'c' || i, 'c', 'c', ARRAY['c', 'c' || i], now() FROM generate_series(0, 9) i;
                INSERT INTO mercato_catalog.category
                SELECT 'c' || i || '_' || j, 'c' || i, 'c', ARRAY['c', 'c' || i, 'c' || i || '_' || j], now()
                  FROM generate_series(0, 9) i, generate_series(0, 9) j;
                INSERT INTO mercato_catalog.product
                SELECT 'p' || lpad(i::text, 6, '0'), 'c' || i %% 10 || '_' || i / 10 %% 10, 't' || i, '',
                       (ARRAY['DRAFT', 'ACTIVE', 'INACTIVE'])[i %% 3 + 1], 1,
                       CASE WHEN i %% 3 > 0 THEN now() END,
                       TIMESTAMPTZ '%2$s' + i / 7 * INTERVAL '1 microsecond', now()
                  FROM generate_series(1, %1$d) i;
                INSERT INTO mercato_catalog.sku
                SELECT product_id || '_' || n, product_id, n, 's', 'x',
                       CASE WHEN n = 4 OR product_id LIKE '%%0' THEN 'INACTIVE' ELSE 'ACTIVE' END,
                       n * 100, 'TWD', 1, now(), now()
                  FROM mercato_catalog.product, generate_series(1, 4) n
                 WHERE product_id NOT LIKE '%%5';
                ANALYZE;
                """.formatted(PRODUCTS, BASE)).update();
    }

    @Test
    void bothQueriesReturnTheSameForEveryCombinationOfFilters() {
        Instant middle = BASE.plusNanos(PRODUCTS / 14 * 1_000L);
        for (ProductStatus status : new ProductStatus[] {null, ProductStatus.ACTIVE}) {
            for (String category : new String[] {null, "c", "c3", "c3_4", "unknown"}) {
                for (Cursor after : new Cursor[] {null, new Cursor(middle, "p009998")}) {
                    Filter filter = new Filter(status, category, after);
                    List<AdminProductListItem> rows = jooqQueries.list(filter, 20);
                    assertThat(rows).as("%s", filter).isEqualTo(jdbcQueries.list(filter, 20));
                    assertThat(rows).hasSize("unknown".equals(category) ? 0 : 21);
                }
            }
        }
    }

    @Test
    void pagingVisitsEveryProductOnceAlthoughSomeShareTheirCreationTime() {
        List<AdminProductListItem> all = new ArrayList<>();
        Cursor after = null;
        do {
            List<AdminProductListItem> rows = jooqQueries.list(new Filter(null, "c3", after), 50);
            boolean more = rows.size() > 50;
            rows = rows.subList(0, Math.min(50, rows.size()));
            all.addAll(rows);
            after = more ? new Cursor(rows.getLast().createdAt(), rows.getLast().productId()) : null;
        } while (after != null);

        assertThat(all).hasSize(PRODUCTS / 10);
        assertThat(new HashSet<>(all)).hasSameSizeAs(all);
    }

    @Test
    void skuCountCoversAllSkusButPricesOnlyActiveOnes() {
        Map<String, AdminProductListItem> byId = new HashMap<>();
        jooqQueries.list(new Filter(null, null, null), 30).forEach(item -> byId.put(item.productId(), item));

        assertThat(byId.get("p019999")).extracting("skuCount", "minPriceMinor", "maxPriceMinor")
                .containsExactly(4, 100L, 300L);
        assertThat(byId.get("p019990")).extracting("skuCount", "minPriceMinor", "maxPriceMinor")
                .containsExactly(4, null, null);
        assertThat(byId.get("p019995")).extracting("skuCount", "minPriceMinor", "maxPriceMinor")
                .containsExactly(0, null, null);
    }

    @Test
    void plansMatchAndUseTheExpectedIndexes() {
        Filter narrow = new Filter(ProductStatus.ACTIVE, "c3_4", new Cursor(BASE.plusSeconds(1), "p"));
        for (Filter filter : List.of(new Filter(null, null, null), narrow)) {
            var query = jooqQueries.listQuery(filter, 20);
            System.out.println("jOOQ SQL: " + query.getSQL());
            List<String> jooqPlan = dsl.fetch("EXPLAIN (ANALYZE, BUFFERS) {0}", query).getValues(0, String.class);
            Map<String, Object> params = new HashMap<>();
            String sql = jdbcQueries.listSql(filter, 20, params);
            List<String> jdbcPlan = new NamedParameterJdbcTemplate(dataSource)
                    .queryForList("EXPLAIN (ANALYZE, BUFFERS) " + sql, params, String.class);
            System.out.println("jOOQ plan:\n" + String.join("\n", jooqPlan));
            System.out.println("JdbcClient plan:\n" + String.join("\n", jdbcPlan));

            assertThat(nodes(jooqPlan)).isEqualTo(nodes(jdbcPlan)).anyMatch(node -> node.contains("uq_sku_position"));
            if (filter == narrow) {
                assertThat(nodes(jooqPlan)).anyMatch(node -> node.contains("idx_product_category"));
            }
        }
    }

    /** The plan's nodes without costs, times and the names of aliases. */
    private static List<String> nodes(List<String> plan) {
        return plan.stream().filter(line -> line.contains("(cost="))
                .map(line -> line.substring(0, line.indexOf("(cost=")).strip()
                        .replaceAll("( on \\w+) \\w+$", "$1")).toList();
    }

    @Test
    void jooqAndJdbcClientRollBackAndCommitTogether() {
        for (boolean rollback : new boolean[] {true, false}) {
            transaction.executeWithoutResult(status -> {
                insertCategory("tx_jooq");
                jdbc.sql("INSERT INTO mercato_catalog.category VALUES ('tx_jdbc', 'tx_jooq', 'x', ARRAY['tx_jdbc'], now())")
                        .update();
                assertThat(dsl.fetchCount(CATEGORY, CATEGORY.CATEGORY_ID.like("tx_%"))).isEqualTo(2);
                if (rollback) {
                    status.setRollbackOnly();
                }
            });
            assertThat(dsl.fetchCount(CATEGORY, CATEGORY.CATEGORY_ID.like("tx_%"))).isEqualTo(rollback ? 0 : 2);
        }
        dsl.deleteFrom(CATEGORY).where(CATEGORY.CATEGORY_ID.like("tx_%")).execute();
    }

    private static void insertCategory(String id) {
        dsl.insertInto(CATEGORY).set(CATEGORY.CATEGORY_ID, id).set(CATEGORY.NAME, "x")
                .set(CATEGORY.PATH, new String[] {id}).set(CATEGORY.CREATED_AT, BASE).execute();
    }

    @Test
    void uniqueViolationBecomesDuplicateKeyExceptionWithTheConstraintName() {
        DuplicateKeyException position = catchThrowableOfType(DuplicateKeyException.class, () -> insertSku("new", 1));
        DuplicateKeyException id = catchThrowableOfType(DuplicateKeyException.class, () -> insertSku("p000001_1", 9));

        assertThat(constraint(position)).isEqualTo(Keys.UQ_SKU_POSITION.getName()).isEqualTo("uq_sku_position");
        assertThat(constraint(id)).isEqualTo(Keys.PK_SKU.getName()).isEqualTo("pk_sku");
    }

    private static void insertSku(String id, int position) {
        dsl.insertInto(SKU).set(SKU.SKU_ID, id).set(SKU.PRODUCT_ID, "p000001").set(SKU.POSITION, position)
                .set(SKU.SELLER_ID, "s").set(SKU.SPEC_NAME, "x").set(SKU.STATUS, SkuStatus.ACTIVE)
                .set(SKU.PRICE_MINOR, 100L).set(SKU.CURRENCY, "TWD").set(SKU.PRICE_VERSION, 1L)
                .set(SKU.CREATED_AT, BASE).set(SKU.UPDATED_AT, BASE).execute();
    }

    private static String constraint(DuplicateKeyException exception) {
        return ((PSQLException) exception.getMostSpecificCause()).getServerErrorMessage().getConstraint();
    }

    @Test
    void forUpdateExcludesOthersAndForShareOnlyExcludesWriters() {
        transaction.executeWithoutResult(outer -> {
            assertThat(jooqQueries.lockProduct("p000001")).contains(ProductStatus.ACTIVE);
            assertThat(jooqQueries.shareLockCategory("c3")).isTrue();

            assertThatThrownBy(() -> otherTransaction.executeWithoutResult(inner ->
                    dsl.selectFrom(PRODUCT).where(PRODUCT.PRODUCT_ID.eq("p000001")).forShare().noWait().fetch()))
                    .isInstanceOf(PessimisticLockingFailureException.class);
            assertThatThrownBy(() -> otherTransaction.executeWithoutResult(inner ->
                    dsl.selectFrom(CATEGORY).where(CATEGORY.CATEGORY_ID.eq("c3")).forUpdate().noWait().fetch()))
                    .isInstanceOf(PessimisticLockingFailureException.class);
            otherTransaction.executeWithoutResult(inner -> assertThat(
                    dsl.selectFrom(CATEGORY).where(CATEGORY.CATEGORY_ID.eq("c3")).forShare().noWait().fetch()).hasSize(1));
        });
    }

    /** The catalog schema has no JSONB, GIN or partial index yet, so this uses a table like those of other modules. */
    @Test
    void arraysJsonbAndInstantsWorkWithTheirIndexes() {
        dsl.execute("""
                CREATE TABLE probe (id INT PRIMARY KEY, tokens TEXT[] NOT NULL, payload JSONB NOT NULL,
                                    at TIMESTAMPTZ NOT NULL, visible BOOLEAN NOT NULL)""");
        dsl.execute("CREATE INDEX probe_tokens ON probe USING gin (tokens)");
        dsl.execute("CREATE INDEX probe_payload ON probe USING gin (payload)");
        dsl.execute("CREATE INDEX probe_visible ON probe (at) WHERE visible");
        dsl.execute("""
                INSERT INTO probe SELECT i, ARRAY['t' || i], jsonb_build_object('n', i),
                       TIMESTAMPTZ '2026-01-01Z' + i * INTERVAL '1 microsecond', i % 100 = 0
                  FROM generate_series(1, 20000) i""");
        dsl.execute("ANALYZE probe");
        var probe = DSL.table("probe");
        var id = DSL.field("id", SQLDataType.INTEGER);
        var tokens = DSL.field("tokens", SQLDataType.CLOB.array());
        var payload = DSL.field("payload", SQLDataType.JSONB);
        var at = DSL.field("at", SQLDataType.INSTANT);
        var visible = DSL.field("visible", SQLDataType.BOOLEAN);

        var byToken = dsl.selectFrom(probe).where(tokens.contains(new String[] {"t7"}));
        var byPayload = dsl.select(payload).from(probe).where(payload.contains(JSONB.valueOf("{\"n\": 7}")));
        var newest = dsl.select(at).from(probe).where(visible).orderBy(at.desc()).limit(1);
        for (var query : Arrays.asList(byToken, byPayload, newest)) {
            System.out.println("probe SQL: " + query.getSQL());
        }

        assertThat(dsl.explain(byToken).plan()).contains("probe_tokens");
        assertThat(dsl.explain(byPayload).plan()).contains("probe_payload");
        assertThat(dsl.explain(newest).plan()).contains("probe_visible");
        assertThat(byToken.fetch()).hasSize(1);
        assertThat(byPayload.fetchSingle().value1()).isEqualTo(JSONB.valueOf("{\"n\": 7}"));
        assertThat(newest.fetchSingle().value1()).isEqualTo(Instant.parse("2026-01-01T00:00:00.020Z"));

        // PostgreSQL rounds what it cannot store, so the application must truncate to microseconds itself.
        dsl.insertInto(probe).set(id, 0).set(tokens, new String[0]).set(payload, JSONB.valueOf("{}"))
                .set(at, Instant.parse("2026-01-02T03:04:05.123456789Z")).set(visible, true).execute();
        assertThat(dsl.select(at).from(probe).where(id.eq(0)).fetchSingle().value1())
                .isEqualTo(Instant.parse("2026-01-02T03:04:05.123457Z"));
    }

    @Test
    void bootDetectsTheDialect() {
        assertThat(dsl.dialect()).isEqualTo(SQLDialect.POSTGRES);
    }
}

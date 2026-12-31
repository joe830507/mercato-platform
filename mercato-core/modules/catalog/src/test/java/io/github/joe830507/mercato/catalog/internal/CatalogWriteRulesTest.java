package io.github.joe830507.mercato.catalog.internal;

import static io.github.joe830507.mercato.catalog.api.ProductStatus.ACTIVE;
import static io.github.joe830507.mercato.catalog.api.ProductStatus.ARCHIVED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import io.github.joe830507.mercato.catalog.api.CatalogException;
import io.github.joe830507.mercato.catalog.api.CatalogException.Reason;
import io.github.joe830507.mercato.catalog.api.Category;
import io.github.joe830507.mercato.catalog.api.NewCategory;
import io.github.joe830507.mercato.catalog.api.NewProduct;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductImage;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.SkuAttribute;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.libs.eventenvelope.Money;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.outbox.OutboxProperties;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Versions, archiving, SKU, image and category rules, including the races between them. */
class CatalogWriteRulesTest {

    private static final String SELLER = "sel_self_operated";
    private static final List<ProductImage> IMAGES =
            List.of(new ProductImage("https://images.example.com/main.jpg", true));

    private static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();
    private static final HikariDataSource DATA_SOURCE = new HikariDataSource();

    static {
        POSTGRES.start();
        DATA_SOURCE.setJdbcUrl(POSTGRES.getJdbcUrl());
        DATA_SOURCE.setUsername(POSTGRES.getUsername());
        DATA_SOURCE.setPassword(POSTGRES.getPassword());
        for (String module : List.of("outbox", "catalog")) {
            Flyway.configure().dataSource(DATA_SOURCE).schemas("mercato_" + module)
                    .locations("classpath:db/migration/" + module).load().migrate();
        }
    }

    private static final JdbcClient JDBC = JdbcClient.create(DATA_SOURCE);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final CatalogService catalog = new CatalogService(
            new CatalogRepository(JDBC, TestDsl.of(DATA_SOURCE), JSON),
            new OutboxWriter(new NamedParameterJdbcTemplate(DATA_SOURCE), JSON, Clock.systemUTC(),
                    new OutboxProperties()),
            new UuidV7Generator(Clock.systemUTC()),
            new JdbcTransactionManager(DATA_SOURCE),
            Clock.systemUTC());

    @Test
    void staleVersionsAreRefusedWithTheCurrentOne() {
        ProductSnapshot product = newProduct(newCategory(null), sku("黑"));
        String id = product.productId();
        String skuId = product.skus().getFirst().skuId();
        catalog.changeStatus(id, 1, ACTIVE);
        Category category = catalog.createCategory(new NewCategory(newId("cat"), null, newId("name")));

        for (ThrowingCallable command : List.<ThrowingCallable>of(
                () -> catalog.changeStatus(id, 1, ACTIVE),
                () -> catalog.changePrice(skuId, 1, Money.twd(100)),
                () -> catalog.changeSkuStatus(skuId, 1, SkuStatus.ACTIVE),
                () -> catalog.addSku(id, 1, sku("白")),
                () -> catalog.updateSku(skuId, 1, "x", color("黑"), null),
                () -> catalog.updateProduct(id, 1, product.categoryId(), "x", "", null, IMAGES))) {
            assertThatThrownBy(command).isInstanceOfSatisfying(CatalogException.class, ex -> {
                assertThat(ex.reason()).isEqualTo(Reason.VERSION_CONFLICT);
                assertThat(ex.currentVersion()).isEqualTo(2);
            });
        }
        assertRefused(Reason.VERSION_CONFLICT, () -> catalog.renameCategory(category.categoryId(), 2, "x"));
        assertRefused(Reason.VERSION_CONFLICT, () -> catalog.deleteCategory(category.categoryId(), 2));
        assertThat(read(id).version()).isEqualTo(2);
    }

    @Test
    void archivedProductsOnlyMoveToAnotherCategory() {
        String category = newCategory(null);
        ProductSnapshot product = newProduct(category, sku("黑"));
        String id = product.productId();
        String skuId = product.skus().getFirst().skuId();
        catalog.changeStatus(id, 1, ARCHIVED);
        String other = newCategory(null);

        for (ThrowingCallable command : List.<ThrowingCallable>of(
                () -> catalog.changeStatus(id, 2, ACTIVE),
                () -> catalog.changeStatus(id, 2, ARCHIVED),
                () -> catalog.changeStatus(id, 1, ARCHIVED),
                () -> catalog.changePrice(skuId, 2, Money.twd(200)),
                () -> catalog.changeSkuStatus(skuId, 2, SkuStatus.INACTIVE),
                () -> catalog.addSku(id, 2, sku("白")),
                () -> catalog.updateSku(skuId, 2, "x", color("黑"), null),
                () -> catalog.updateProduct(id, 2, other, "改名", "", null, IMAGES))) {
            assertRefused(Reason.INVALID_STATUS_TRANSITION, command);
        }
        ProductSnapshot moved = catalog.updateProduct(id, 2, other, "商品", "", null, IMAGES);

        assertThat(moved.categoryId()).isEqualTo(other);
        assertThat(moved.status()).isEqualTo(ARCHIVED);
        assertThat(moved.version()).isEqualTo(3);
    }

    @Test
    void skusOfAProductShareAttributeNamesAndDifferInValues() {
        String category = newCategory(null);
        ProductSnapshot product = newProduct(category, sku("黑"));
        String id = product.productId();
        String first = product.skus().getFirst().skuId();

        // A single SKU may still change its attribute names.
        catalog.updateSku(first, 1, first, List.of(new SkuAttribute("Color", "Black")), null);
        catalog.updateSku(first, 2, first, color("黑"), null);
        catalog.addSku(id, 3, sku("白"));

        assertRefused(Reason.SKU_SPEC_NAMES_MISMATCH,
                () -> catalog.addSku(id, 4, sku(List.of(new SkuAttribute("尺寸", "L")))));
        assertRefused(Reason.SKU_SPEC_NAMES_MISMATCH, () -> catalog.addSku(id, 4, sku(List.of())));
        assertRefused(Reason.SKU_SPEC_DUPLICATE, () -> catalog.addSku(id, 4, sku(" 黑 ")));
        assertRefused(Reason.SKU_SPEC_DUPLICATE, () -> catalog.updateSku(first, 4, first, color("白"), null));
        assertRefused(Reason.SKU_SPEC_NAMES_MISMATCH, () -> newProduct(category, sku("黑"), sku(List.of())));
        assertRefused(Reason.SKU_SPEC_DUPLICATE, () -> newProduct(category, sku("a"), sku("Ａ")));
        assertThat(read(id).version()).isEqualTo(4);
    }

    @Test
    void skuCodesAreUniquePerSellerIgnoringCase() {
        String category = newCategory(null);
        String code = newId("Code");
        ProductSnapshot product = newProduct(category, coded(code, "黑"), sku("白"));

        assertRefused(Reason.SKU_CODE_EXISTS,
                () -> newProduct(category, coded(code.toUpperCase(), "黑")));
        assertRefused(Reason.SKU_CODE_EXISTS,
                () -> catalog.addSku(product.productId(), 1, coded(code.toLowerCase(), "紅")));
        assertRefused(Reason.SKU_CODE_EXISTS, () -> newProduct(category, coded("same", "黑"), coded("SAME", "白")));
        // Changing only the case of its own code is a real change.
        assertThat(catalog.updateSku(product.skus().getFirst().skuId(), 1, code.toUpperCase(), color("黑"), null)
                .version()).isEqualTo(2);
    }

    @Test
    void sameCodesInOppositeOrderDoNotDeadlock() throws Exception {
        String category = newCategory(null);
        for (int round = 0; round < 20; round++) {
            String a = newId("a");
            String b = newId("b");
            List<Throwable> failures = race(
                    () -> newProduct(category, coded(a, "黑"), coded(b, "白")),
                    () -> newProduct(category, coded(b, "黑"), coded(a, "白")));
            assertThat(failures).singleElement().isInstanceOfSatisfying(CatalogException.class,
                    ex -> assertThat(ex.reason()).isEqualTo(Reason.SKU_CODE_EXISTS));
        }
    }

    @Test
    void retiringTheLastTwoSkusAtOnceLeavesOne() throws Exception {
        String category = newCategory(null);
        for (int round = 0; round < 20; round++) {
            ProductSnapshot product = newProduct(category, sku("黑"), sku("白"));
            String id = product.productId();
            catalog.changeStatus(id, 1, ACTIVE);

            assertThat(race(
                    () -> catalog.changeSkuStatus(product.skus().get(0).skuId(), 2, SkuStatus.INACTIVE),
                    () -> catalog.changeSkuStatus(product.skus().get(1).skuId(), 2, SkuStatus.INACTIVE)))
                    .hasSize(1);
            assertThat(read(id).listedSkus()).hasSize(1);
        }
    }

    @Test
    void attachingAProductAndAddingASubcategoryNeverBothSucceed() throws Exception {
        for (int round = 0; round < 20; round++) {
            String category = newCategory(null);

            assertThat(race(() -> newProduct(category), () -> newCategory(category))).singleElement()
                    .isInstanceOfSatisfying(CatalogException.class, ex -> assertThat(ex.reason())
                            .isIn(Reason.CATEGORY_NOT_LEAF, Reason.CATEGORY_HAS_PRODUCTS));
        }
    }

    @Test
    void publishingNeedsAnImageWhichAListedProductKeeps() {
        String category = newCategory(null);
        String id = newId("prd");
        catalog.createProduct(new NewProduct(
                id, SELLER, category, "商品", "", null, List.of(), List.of(sku("黑"))));

        assertRefused(Reason.PRIMARY_IMAGE_REQUIRED, () -> catalog.changeStatus(id, 1, ACTIVE));
        catalog.updateProduct(id, 1, category, "商品", "", null, IMAGES);
        catalog.changeStatus(id, 2, ACTIVE);
        assertRefused(Reason.PRIMARY_IMAGE_REQUIRED,
                () -> catalog.updateProduct(id, 3, category, "商品", "", null, List.of()));
        assertThat(read(id).images()).isEqualTo(IMAGES);
    }

    @Test
    void aProductHasAtMostOneHundredSkus() {
        String category = newCategory(null);
        NewSku[] skus = IntStream.range(0, 100).mapToObj(i -> sku("色" + i)).toArray(NewSku[]::new);
        ProductSnapshot product = newProduct(category, skus);

        assertThatIllegalArgumentException().isThrownBy(() -> catalog.addSku(product.productId(), 1, sku("多")));
        // The version is checked first.
        assertRefused(Reason.VERSION_CONFLICT, () -> catalog.addSku(product.productId(), 2, sku("多")));
        List<NewSku> tooMany = new ArrayList<>(List.of(skus));
        tooMany.add(sku("多"));
        assertThatIllegalArgumentException().isThrownBy(() -> newProduct(category, tooMany.toArray(NewSku[]::new)));
    }

    @Test
    void categoriesAreAtMostThreeLevelsAndNamedUniquelyAmongSiblings() {
        String name = newId("Name");
        Category root = catalog.createCategory(new NewCategory(newId("cat"), null, name));
        Category child = catalog.createCategory(new NewCategory(newId("cat"), root.categoryId(), name));
        Category grandchild = catalog.createCategory(new NewCategory(newId("cat"), child.categoryId(), name));
        Category sibling = catalog.createCategory(new NewCategory(newId("cat"), root.categoryId(), "other"));

        assertThatIllegalArgumentException().isThrownBy(() -> newCategory(grandchild.categoryId()));
        assertRefused(Reason.CATEGORY_NAME_EXISTS, () -> catalog.createCategory(
                new NewCategory(newId("cat"), null, "\u3000" + name.toUpperCase() + " ")));
        assertRefused(Reason.CATEGORY_NAME_EXISTS,
                () -> catalog.renameCategory(sibling.categoryId(), 1, name.toLowerCase()));
    }

    @Test
    void categoriesAreNotLeavesOrEmptyForever() {
        String parent = newCategory(null);
        String child = newCategory(parent);
        ProductSnapshot product = newProduct(child);
        String other = newCategory(null);

        assertRefused(Reason.CATEGORY_HAS_CHILDREN, () -> catalog.deleteCategory(parent, 1));
        assertRefused(Reason.CATEGORY_HAS_PRODUCTS, () -> catalog.deleteCategory(child, 1));
        assertRefused(Reason.CATEGORY_HAS_PRODUCTS, () -> newCategory(child));
        assertRefused(Reason.CATEGORY_NOT_LEAF, () -> newProduct(parent));
        assertRefused(Reason.CATEGORY_NOT_LEAF,
                () -> catalog.updateProduct(product.productId(), 1, parent, "商品", "", null, IMAGES));

        catalog.updateProduct(product.productId(), 1, other, "商品", "", null, IMAGES);
        catalog.deleteCategory(child, 1);
        catalog.deleteCategory(parent, 1);
        assertThat(catalog.listCategories()).extracting(Category::categoryId).doesNotContain(parent, child);
        assertRefused(Reason.CATEGORY_NOT_FOUND, () -> catalog.deleteCategory(child, 1));
        assertRefused(Reason.CATEGORY_NOT_FOUND, () -> newProduct(child));
    }

    @Test
    void everyCategoryChangeWritesOneEventAndDeletionIsMarked() {
        String id = newCategory(null);
        String name = catalog.listCategories().stream()
                .filter(c -> c.categoryId().equals(id)).findFirst().orElseThrow().name();
        String renamed = newId("renamed");

        catalog.renameCategory(id, 1, name); // no change
        assertThat(catalog.renameCategory(id, 1, renamed).version()).isEqualTo(2);
        catalog.deleteCategory(id, 2);

        List<JsonNode> events = JDBC.sql("""
                        SELECT payload FROM mercato_outbox.outbox_events
                         WHERE partition_key = ? ORDER BY sequence_id
                        """)
                .param(id)
                .query((rs, row) -> JSON.readTree(rs.getString("payload")))
                .list();
        assertThat(events).extracting(e -> e.get("eventType").asString())
                .containsOnly("mercato.category.changed").hasSize(3);
        assertThat(events).extracting(e -> e.get("aggregateType").asString()).containsOnly("category");
        assertThat(events).extracting(e -> e.get("aggregateVersion").asLong()).containsExactly(1L, 2L, 3L);
        assertThat(events).extracting(e -> e.get("idempotencyKey").asString())
                .containsExactly("category:" + id + ":v1:changed", "category:" + id + ":v2:changed",
                        "category:" + id + ":v3:changed");
        assertThat(events.getLast().get("data")).isEqualTo(JSON.readTree("""
                {"categoryId": "%s", "parentId": null, "name": "%s", "path": ["%s"], "version": 3, "deleted": true}
                """.formatted(id, renamed, id)));
    }

    @Test
    void theDatabaseItselfRefusesAForeignSellerAndARepeatedSpec() {
        ProductSnapshot product = newProduct(newCategory(null), sku("黑"), sku("白"));
        String first = product.skus().get(0).skuId();
        String second = product.skus().get(1).skuId();

        assertThatThrownBy(() -> JDBC.sql("UPDATE mercato_catalog.sku SET seller_id = 'other' WHERE sku_id = ?")
                .param(first).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> JDBC.sql("""
                        UPDATE mercato_catalog.sku SET spec_key =
                            (SELECT spec_key FROM mercato_catalog.sku WHERE sku_id = ?) WHERE sku_id = ?
                        """)
                .param(first).param(second).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void malformedIdsAreUnknownAndNeverReachTheDatabase() {
        for (String id : List.of("a\u0000", "not an id", "x".repeat(65))) {
            assertRefused(Reason.CATEGORY_NOT_FOUND, () -> newCategory(id));
            assertRefused(Reason.CATEGORY_NOT_FOUND, () -> newProduct(id));
            assertRefused(Reason.CATEGORY_NOT_FOUND, () -> catalog.renameCategory(id, 1, "x"));
            assertRefused(Reason.CATEGORY_NOT_FOUND, () -> catalog.deleteCategory(id, 1));
            assertRefused(Reason.CATEGORY_NOT_FOUND,
                    () -> catalog.updateProduct("prd_x", 1, id, "x", "", null, IMAGES));
            assertRefused(Reason.PRODUCT_NOT_FOUND, () -> catalog.changeStatus(id, 1, ACTIVE));
            assertRefused(Reason.PRODUCT_NOT_FOUND, () -> catalog.addSku(id, 1, sku("黑")));
            assertRefused(Reason.SKU_NOT_FOUND, () -> catalog.updateSku(id, 1, "x", color("黑"), null));
            assertRefused(Reason.SKU_NOT_FOUND, () -> catalog.changePrice(id, 1, Money.twd(100)));
            assertRefused(Reason.SKU_NOT_FOUND, () -> catalog.changeSkuStatus(id, 1, SkuStatus.ACTIVE));
            assertThat(catalog.findProducts(List.of(id))).isEmpty();
            assertThat(catalog.findSkus(List.of(id))).isEmpty();
        }
    }

    /** Starts both at the same moment and returns what went wrong. */
    private static List<Throwable> race(Runnable first, Runnable second) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        List<Throwable> failures = new ArrayList<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            List<Future<Object>> results = new ArrayList<>();
            for (Runnable task : List.of(first, second)) {
                results.add(executor.submit(() -> {
                    start.await();
                    task.run();
                    return null;
                }));
            }
            for (Future<Object> result : results) {
                try {
                    result.get();
                } catch (java.util.concurrent.ExecutionException ex) {
                    failures.add(ex.getCause());
                }
            }
        }
        return failures;
    }

    private ProductSnapshot newProduct(String categoryId, NewSku... skus) {
        return catalog.createProduct(new NewProduct(
                newId("prd"), SELLER, categoryId, "商品", "", null, IMAGES, List.of(skus)));
    }

    private String newCategory(String parentId) {
        String id = newId("cat");
        catalog.createCategory(new NewCategory(id, parentId, id));
        return id;
    }

    private ProductSnapshot read(String productId) {
        return catalog.findProducts(List.of(productId)).getFirst();
    }

    private static NewSku sku(String color) {
        return sku(color(color));
    }

    private static NewSku sku(List<SkuAttribute> attributes) {
        String id = newId("sku");
        return new NewSku(id, id, attributes, null, null, Money.twd(100));
    }

    private static NewSku coded(String code, String color) {
        return new NewSku(newId("sku"), code, color(color), null, null, Money.twd(100));
    }

    private static List<SkuAttribute> color(String value) {
        return List.of(new SkuAttribute("顏色", value));
    }

    private static String newId(String prefix) {
        return prefix + "_" + UUID.randomUUID();
    }

    private static void assertRefused(Reason reason, ThrowingCallable command) {
        assertThatThrownBy(command).isInstanceOfSatisfying(
                CatalogException.class, ex -> assertThat(ex.reason()).isEqualTo(reason));
    }
}

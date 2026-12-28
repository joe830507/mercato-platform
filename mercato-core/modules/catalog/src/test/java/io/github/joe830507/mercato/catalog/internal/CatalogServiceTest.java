package io.github.joe830507.mercato.catalog.internal;

import static io.github.joe830507.mercato.catalog.api.ProductStatus.ACTIVE;
import static io.github.joe830507.mercato.catalog.api.ProductStatus.DRAFT;
import static io.github.joe830507.mercato.catalog.api.ProductStatus.INACTIVE;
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
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuOffer;
import io.github.joe830507.mercato.catalog.api.SkuSnapshot;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.libs.eventenvelope.Money;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.outbox.OutboxProperties;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.LongStream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class CatalogServiceTest {

    private static final Instant NOW = Instant.parse("2026-01-02T03:04:05.123456789Z");
    private static final Instant NOW_STORED = Instant.parse("2026-01-02T03:04:05.123456Z");
    private static final String SELLER = "sel_self_operated";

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

    private static final JdbcTransactionManager TRANSACTIONS = new JdbcTransactionManager(DATA_SOURCE);
    private static final JdbcClient JDBC = JdbcClient.create(DATA_SOURCE);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final Duration HOUR = Duration.ofHours(1);

    private final CatalogService catalog = catalogAt(CLOCK);

    private static CatalogService catalogAt(Clock clock) {
        return new CatalogService(
                new CatalogRepository(JDBC),
                new OutboxWriter(new NamedParameterJdbcTemplate(DATA_SOURCE), JSON, clock, new OutboxProperties()),
                new UuidV7Generator(clock),
                TRANSACTIONS,
                clock);
    }

    @Test
    void productHasSeveralSkusWithSellerPriceAndPriceVersion() {
        String category = newCategory(null);
        String id = newId("prd");
        catalog.createProduct(new NewProduct(id, category, "無線耳機", "描述", List.of(
                sku(id + "_c", "黑色", 299_000), sku(id + "_a", "白色", 319_000), sku(id + "_b", "藍色", 100))));

        ProductSnapshot product = read(id);

        assertThat(product).isEqualTo(new ProductSnapshot(
                id, 1, DRAFT, category, List.of(category), "無線耳機", "描述", null, List.of(
                        new SkuSnapshot(id + "_c", SELLER, "黑色", SkuStatus.ACTIVE, 299_000, "TWD", 1),
                        new SkuSnapshot(id + "_a", SELLER, "白色", SkuStatus.ACTIVE, 319_000, "TWD", 1),
                        new SkuSnapshot(id + "_b", SELLER, "藍色", SkuStatus.ACTIVE, 100, "TWD", 1))));
        assertThat(catalog.findSkus(List.of(id + "_b", id + "_a", "sku_unknown"))).containsExactly(
                new SkuOffer(product.skus().get(1), id, "無線耳機", DRAFT),
                new SkuOffer(product.skus().get(2), id, "無線耳機", DRAFT));
    }

    @Test
    void idsCannotBeReused() {
        ProductSnapshot existing = newProduct(ACTIVE, 100);
        String skuId = existing.skus().getFirst().skuId();
        String newProductId = newId("prd");

        assertRefused(Reason.DUPLICATE_ID, () -> catalog.createProduct(new NewProduct(
                existing.productId(), existing.categoryId(), "x", "", List.of())));
        assertRefused(Reason.DUPLICATE_ID, () -> catalog.createProduct(new NewProduct(
                newProductId, existing.categoryId(), "x", "", List.of(sku(skuId, "x", 100)))));
        assertRefused(Reason.DUPLICATE_ID, () -> catalog.addSku(existing.productId(), sku(skuId, "x", 100)));
        assertRefused(Reason.DUPLICATE_ID, () -> catalog.createCategory(
                new NewCategory(existing.categoryId(), null, "x")));

        assertThat(read(existing.productId())).isEqualTo(existing);
        assertThat(catalog.findProducts(List.of(newProductId))).isEmpty();
        assertThat(events(newProductId)).isEmpty();
    }

    @Test
    void priceVersionIncreasesOnlyWhenThePriceReallyChanges() {
        ProductSnapshot product = newProduct(ACTIVE, 100, 100);
        String skuId = product.skus().getFirst().skuId();

        catalog.changePrice(skuId, Money.twd(200));
        catalog.changePrice(skuId, Money.twd(200));
        catalog.changePrice(skuId, Money.twd(300));
        catalog.changePrice(skuId, Money.twd(200));

        ProductSnapshot changed = read(product.productId());
        assertThat(changed.skus()).extracting(SkuSnapshot::priceMinor).containsExactly(200L, 100L);
        assertThat(changed.skus()).extracting(SkuSnapshot::priceVersion).containsExactly(4L, 1L);
        assertThat(changed.version()).isEqualTo(product.version() + 3);
        assertThat(events(product.productId())).hasSize((int) changed.version());
    }

    @Test
    void concurrentPriceChangesNeverLoseOrSkipAVersion() throws Exception {
        ProductSnapshot product = newProduct(ACTIVE, 100, 100);
        String first = product.skus().get(0).skuId();
        String second = product.skus().get(1).skuId();

        try (ExecutorService executor = Executors.newFixedThreadPool(4)) {
            for (int round = 1; round <= 100; round++) {
                // Distinct prices, so whatever the order each of the four is a real change.
                long price = round * 1_000L;
                List<Callable<ProductSnapshot>> tasks = List.of(
                        () -> catalog.changePrice(first, Money.twd(price)),
                        () -> catalog.changePrice(first, Money.twd(price + 100)),
                        () -> catalog.changePrice(second, Money.twd(price)),
                        () -> catalog.changePrice(second, Money.twd(price + 100)));
                for (Future<ProductSnapshot> result : executor.invokeAll(tasks)) {
                    result.get();
                }
            }
        }

        ProductSnapshot changed = read(product.productId());
        assertThat(changed.skus()).extracting(SkuSnapshot::priceVersion).containsExactly(201L, 201L);
        assertThat(changed.version()).isEqualTo(product.version() + 400);
        assertThat(events(product.productId()))
                .extracting(event -> event.get("aggregateVersion").asLong())
                .containsExactlyElementsOf(LongStream.rangeClosed(1, changed.version()).boxed().toList());
    }

    @ParameterizedTest
    @ValueSource(longs = {150, 0, -100, Long.MIN_VALUE, Long.MAX_VALUE})
    void invalidPriceIsRejectedAndChangesNothing(long price) {
        ProductSnapshot product = newProduct(ACTIVE, 100);

        assertThatIllegalArgumentException().isThrownBy(
                () -> catalog.changePrice(product.skus().getFirst().skuId(), Money.twd(price)));
        assertThatIllegalArgumentException().isThrownBy(
                () -> catalog.addSku(product.productId(), sku(newId("sku"), "x", price)));

        assertThat(read(product.productId())).isEqualTo(product);
    }

    @Test
    void onlyTwdIsAcceptedAndVeryLargePricesAreKeptExactly() {
        String skuId = newProduct(ACTIVE, 100).skus().getFirst().skuId();
        long largest = Long.MAX_VALUE / 100 * 100;

        assertThatIllegalArgumentException().isThrownBy(
                () -> catalog.changePrice(skuId, new Money(100, "USD")));

        assertThat(catalog.changePrice(skuId, Money.twd(largest)).skus().getFirst().priceMinor()).isEqualTo(largest);
    }

    @ParameterizedTest
    @CsvSource({
        "DRAFT, DRAFT, true", "DRAFT, ACTIVE, true", "DRAFT, INACTIVE, false",
        "ACTIVE, DRAFT, false", "ACTIVE, ACTIVE, true", "ACTIVE, INACTIVE, true",
        "INACTIVE, DRAFT, false", "INACTIVE, ACTIVE, true", "INACTIVE, INACTIVE, true"
    })
    void statusChanges(ProductStatus from, ProductStatus to, boolean allowed) {
        ProductSnapshot product = newProduct(from, 100);

        if (allowed) {
            catalog.changeStatus(product.productId(), to);
        } else {
            assertRefused(Reason.INVALID_STATUS_CHANGE, () -> catalog.changeStatus(product.productId(), to));
        }

        ProductSnapshot after = read(product.productId());
        boolean changed = allowed && from != to;
        assertThat(after.status()).isEqualTo(changed ? to : from);
        assertThat(after.version()).isEqualTo(product.version() + (changed ? 1 : 0));
        assertThat(events(product.productId())).hasSize((int) after.version());
        assertThat(after.listedAt()).isEqualTo(after.status() == DRAFT ? null : NOW_STORED);
    }

    @Test
    void listingTimeIsThatOfTheLatestListing() {
        String id = newProduct(ACTIVE, 100).productId();
        CatalogService later = catalogAt(Clock.offset(CLOCK, HOUR));

        assertThat(later.changeStatus(id, ACTIVE).listedAt()).isEqualTo(NOW_STORED);
        assertThat(later.changeStatus(id, INACTIVE).listedAt()).isEqualTo(NOW_STORED);
        assertThat(later.changeStatus(id, ACTIVE).listedAt()).isEqualTo(NOW_STORED.plus(HOUR));
    }

    @Test
    void buyersSeeOnlyActiveSkusOfActiveProducts() {
        ProductSnapshot product = newProduct(ACTIVE, 100, 200);
        String id = product.productId();
        String first = product.skus().get(0).skuId();
        String second = product.skus().get(1).skuId();

        ProductSnapshot oneLeft = catalog.changeSkuStatus(first, SkuStatus.INACTIVE);
        assertThat(oneLeft.version()).isEqualTo(product.version() + 1);
        assertThat(oneLeft.listedSkus()).extracting(SkuSnapshot::skuId).containsExactly(second);
        assertThat(catalog.findSkus(List.of(first, second)))
                .allSatisfy(offer -> assertThat(offer.available()).isEqualTo(offer.sku().skuId().equals(second)));

        assertThat(catalog.changeSkuStatus(second, SkuStatus.INACTIVE).listedSkus()).isEmpty();
        assertThat(catalog.changeSkuStatus(first, SkuStatus.ACTIVE).listedSkus()).hasSize(1);
        catalog.changeStatus(id, INACTIVE);
        assertThat(read(id).listedSkus()).isEmpty();
        assertThat(catalog.findSkus(List.of(first, second))).noneMatch(SkuOffer::available);
    }

    @Test
    void everyKindOfChangeWritesOneEventWithTheFullStateOfThatVersion() {
        ProductSnapshot created = newProduct(DRAFT, 100);
        String id = created.productId();
        String skuId = created.skus().getFirst().skuId();
        String category = newCategory(newCategory(null));

        List<ProductSnapshot> versions = List.of(
                created,
                catalog.updateProduct(id, category, "新名稱", "新描述"),
                catalog.addSku(id, sku(newId("sku"), "紅色", 500)),
                catalog.renameSku(skuId, "黑色"),
                catalog.changePrice(skuId, Money.twd(700)),
                catalog.changeSkuStatus(skuId, SkuStatus.INACTIVE),
                catalog.changeStatus(id, ACTIVE),
                catalog.changeStatus(id, INACTIVE));

        // Repeating the current values is not a change.
        catalog.updateProduct(id, category, "新名稱", "新描述");
        catalog.renameSku(skuId, "黑色");
        catalog.changeSkuStatus(skuId, SkuStatus.INACTIVE);

        assertThat(versions).extracting(ProductSnapshot::version).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
        assertThat(events(id))
                .extracting(event -> JSON.treeToValue(event.get("data"), ProductSnapshot.class))
                .containsExactlyElementsOf(versions);
        assertThat(events(id)).allSatisfy(event -> {
            assertThat(event.get("eventType").asString()).isEqualTo("mercato.product.changed");
            assertThat(event.get("partitionKey").asString()).isEqualTo(id);
            assertThat(event.get("aggregateId").asString()).isEqualTo(id);
        });
    }

    @Test
    void rolledBackChangeLeavesNoEvent() {
        ProductSnapshot product = newProduct(ACTIVE, 100);

        new TransactionTemplate(TRANSACTIONS).executeWithoutResult(tx -> {
            catalog.changePrice(product.skus().getFirst().skuId(), Money.twd(900));
            tx.setRollbackOnly();
        });

        assertThat(read(product.productId())).isEqualTo(product);
        assertThat(events(product.productId())).hasSize((int) product.version());
    }

    @Test
    void categoriesFormATreeListedParentsFirst() {
        String root = newCategory(null);
        String child = newCategory(root);
        String grandchild = newCategory(child);

        assertThat(catalog.listCategories()).filteredOn(c -> c.path().contains(root)).containsExactly(
                new Category(root, null, "分類", List.of(root)),
                new Category(child, root, "分類", List.of(root, child)),
                new Category(grandchild, child, "分類", List.of(root, child, grandchild)));
        assertThat(newProductIn(grandchild).categoryPath()).containsExactly(root, child, grandchild);
        assertRefused(Reason.CATEGORY_NOT_FOUND, () -> newCategory("cat_unknown"));
        assertRefused(Reason.CATEGORY_NOT_FOUND, () -> newProductIn("cat_unknown"));
    }

    @Test
    void unknownProductsAndSkusAreRefused() {
        assertRefused(Reason.PRODUCT_NOT_FOUND, () -> catalog.changeStatus("prd_unknown", ACTIVE));
        assertRefused(Reason.SKU_NOT_FOUND, () -> catalog.changePrice("sku_unknown", Money.twd(100)));
    }

    @Test
    void listsEveryProductIdOncePageByPage() {
        for (int i = 0; i < 7; i++) {
            newProduct(DRAFT, 100);
        }
        List<String> paged = new ArrayList<>();
        List<String> page = catalog.listProductIds("", 3);
        while (!page.isEmpty()) {
            paged.addAll(page);
            page = catalog.listProductIds(page.getLast(), 3);
        }

        assertThat(paged).containsExactlyElementsOf(
                JDBC.sql("SELECT product_id FROM mercato_catalog.product ORDER BY product_id").query(String.class).list());
    }

    @Test
    void sampleDataCoversTheSupportedCasesAndCanBeLoadedTwice() throws Exception {
        SampleDataLoader loader = new SampleDataLoader(catalog, JSON, TRANSACTIONS);

        loader.run(null);
        List<ProductSnapshot> loaded = sampleProducts();
        loader.run(null);

        assertThat(sampleProducts()).isEqualTo(loaded).isNotEmpty();
        assertThat(loaded).extracting(ProductSnapshot::status).contains(DRAFT, ACTIVE, INACTIVE);
        assertThat(loaded).anySatisfy(product -> assertThat(product.listedSkus()).hasSizeGreaterThan(1));
        assertThat(loaded).anySatisfy(product -> assertThat(product.skus())
                .extracting(SkuSnapshot::status).contains(SkuStatus.ACTIVE, SkuStatus.INACTIVE));
        assertThat(loaded).anySatisfy(product -> assertThat(product.categoryPath()).hasSize(3));
    }

    private List<ProductSnapshot> sampleProducts() {
        return catalog.findProducts(catalog.listProductIds("", 10_000)).stream()
                .filter(product -> product.categoryPath().stream().anyMatch(
                        List.of("cat_electronics", "cat_home", "cat_fashion")::contains))
                .toList();
    }

    private ProductSnapshot newProduct(ProductStatus status, long... prices) {
        String id = newId("prd");
        List<NewSku> skus = LongStream.of(prices).mapToObj(price -> sku(newId("sku"), "規格", price)).toList();
        ProductSnapshot product = catalog.createProduct(new NewProduct(id, newCategory(null), "商品", "", skus));
        if (status != DRAFT) {
            product = catalog.changeStatus(id, ACTIVE);
        }
        return status == INACTIVE ? catalog.changeStatus(id, INACTIVE) : product;
    }

    private ProductSnapshot newProductIn(String categoryId) {
        return catalog.createProduct(new NewProduct(newId("prd"), categoryId, "商品", "", List.of()));
    }

    private String newCategory(String parentId) {
        String id = newId("cat");
        catalog.createCategory(new NewCategory(id, parentId, "分類"));
        return id;
    }

    private ProductSnapshot read(String productId) {
        return catalog.findProducts(List.of(productId)).getFirst();
    }

    private static List<JsonNode> events(String productId) {
        return JDBC.sql("""
                        SELECT payload FROM mercato_outbox.outbox_events
                         WHERE topic = 'mercato.catalog.events.v1' AND partition_key = ?
                         ORDER BY sequence_id
                        """)
                .param(productId)
                .query((rs, row) -> JSON.readTree(rs.getString("payload")))
                .list();
    }

    private static NewSku sku(String skuId, String specName, long price) {
        return new NewSku(skuId, SELLER, specName, Money.twd(price));
    }

    private static String newId(String prefix) {
        return prefix + "_" + UUID.randomUUID();
    }

    private static void assertRefused(Reason reason, ThrowingCallable command) {
        assertThatThrownBy(command).isInstanceOfSatisfying(
                CatalogException.class, ex -> assertThat(ex.reason()).isEqualTo(reason));
    }
}

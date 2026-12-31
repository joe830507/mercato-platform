package io.github.joe830507.mercato.catalog.internal;

import static io.github.joe830507.mercato.catalog.api.ProductStatus.ACTIVE;
import static io.github.joe830507.mercato.catalog.api.ProductStatus.ARCHIVED;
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
import io.github.joe830507.mercato.catalog.api.ProductImage;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuAttribute;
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
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessException;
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

    private static final List<ProductImage> IMAGES =
            List.of(new ProductImage("https://images.example.com/main.jpg", true));

    private final CatalogService catalog = catalogAt(CLOCK);

    private static CatalogService catalogAt(Clock clock) {
        return new CatalogService(
                new CatalogRepository(JDBC, JSON),
                new OutboxWriter(new NamedParameterJdbcTemplate(DATA_SOURCE), JSON, clock, new OutboxProperties()),
                new UuidV7Generator(clock),
                TRANSACTIONS,
                clock);
    }

    @Test
    void productHasSeveralSkusWithSellerPriceAndPriceVersion() {
        String category = newCategory(null);
        String id = newId("prd");
        List<ProductImage> images = List.of(
                new ProductImage("https://images.example.com/side.jpg", false),
                new ProductImage("https://images.example.com/main.jpg", true));
        catalog.createProduct(new NewProduct(id, SELLER, category, "無線耳機", "描述", "Nova", images, List.of(
                sku(id + "_c", "黑色", 299_000), sku(id + "_a", "白色", 319_000), sku(id + "_b", "藍色", 100))));

        ProductSnapshot product = read(id);

        assertThat(product).isEqualTo(new ProductSnapshot(
                id, 1, DRAFT, category, List.of(category), "無線耳機", "描述", null, List.of(
                        skuSnapshot(id + "_c", "黑色", 299_000),
                        skuSnapshot(id + "_a", "白色", 319_000),
                        skuSnapshot(id + "_b", "藍色", 100)),
                SELLER, "Nova", images));
        assertThat(catalog.findSkus(List.of(id + "_b", id + "_a", "sku_unknown"))).containsExactly(
                new SkuOffer(product.skus().get(1), id, "無線耳機", DRAFT),
                new SkuOffer(product.skus().get(2), id, "無線耳機", DRAFT));
    }

    @Test
    void idsCannotBeReused() {
        ProductSnapshot existing = newProduct(ACTIVE, 100);
        String skuId = existing.skus().getFirst().skuId();
        String newProductId = newId("prd");
        String category = existing.categoryId();

        assertRefused(Reason.DUPLICATE_ID, () -> catalog.createProduct(
                product(existing.productId(), category, List.of())));
        assertRefused(Reason.DUPLICATE_ID, () -> catalog.createProduct(
                product(newProductId, category, List.of(sku(skuId, "x", "code-" + newProductId, 100)))));
        assertRefused(Reason.DUPLICATE_ID, () -> catalog.addSku(
                existing.productId(), existing.version(), sku(skuId, "x", "code-" + newProductId, 100)));
        assertRefused(Reason.DUPLICATE_ID, () -> catalog.createCategory(new NewCategory(category, null, "x")));

        assertThat(read(existing.productId())).isEqualTo(existing);
        assertThat(catalog.findProducts(List.of(newProductId))).isEmpty();
        assertThat(events(newProductId)).isEmpty();
    }

    @Test
    void priceVersionIncreasesOnlyWhenThePriceReallyChanges() {
        ProductSnapshot product = newProduct(ACTIVE, 100, 100);
        String skuId = product.skus().getFirst().skuId();

        changePrice(skuId, 200);
        changePrice(skuId, 200);
        changePrice(skuId, 300);
        changePrice(skuId, 200);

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
                        () -> changePriceRetrying(first, price),
                        () -> changePriceRetrying(first, price + 100),
                        () -> changePriceRetrying(second, price),
                        () -> changePriceRetrying(second, price + 100));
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
    @ValueSource(longs = {150, 99, 0, -100, 10_000_000_100L, Long.MIN_VALUE, Long.MAX_VALUE})
    void invalidPriceIsRejectedAndChangesNothing(long price) {
        ProductSnapshot product = newProduct(ACTIVE, 100);

        assertThatIllegalArgumentException().isThrownBy(
                () -> changePrice(product.skus().getFirst().skuId(), price));
        assertThatIllegalArgumentException().isThrownBy(() -> catalog.addSku(
                product.productId(), product.version(), sku(newId("sku"), "x", price)));

        assertThat(read(product.productId())).isEqualTo(product);
    }

    @Test
    void onlyTwdUpToTheLimitIsAccepted() {
        ProductSnapshot product = newProduct(ACTIVE, 100);
        String skuId = product.skus().getFirst().skuId();

        assertThatIllegalArgumentException().isThrownBy(
                () -> catalog.changePrice(skuId, product.version(), new Money(100, "USD")));

        assertThat(changePrice(skuId, 10_000_000_000L).skus().getFirst().priceMinor()).isEqualTo(10_000_000_000L);
    }

    @ParameterizedTest
    @CsvSource({
        "DRAFT, DRAFT, true", "DRAFT, ACTIVE, true", "DRAFT, INACTIVE, false", "DRAFT, ARCHIVED, true",
        "ACTIVE, DRAFT, false", "ACTIVE, ACTIVE, true", "ACTIVE, INACTIVE, true", "ACTIVE, ARCHIVED, true",
        "INACTIVE, DRAFT, false", "INACTIVE, ACTIVE, true", "INACTIVE, INACTIVE, true", "INACTIVE, ARCHIVED, true",
        "ARCHIVED, DRAFT, false", "ARCHIVED, ACTIVE, false", "ARCHIVED, INACTIVE, false", "ARCHIVED, ARCHIVED, false"
    })
    void statusChanges(ProductStatus from, ProductStatus to, boolean allowed) {
        ProductSnapshot product = newProduct(from, 100);

        if (allowed) {
            changeStatus(product.productId(), to);
        } else {
            assertRefused(Reason.INVALID_STATUS_TRANSITION, () -> changeStatus(product.productId(), to));
        }

        ProductSnapshot after = read(product.productId());
        boolean changed = allowed && from != to;
        assertThat(after.status()).isEqualTo(changed ? to : from);
        assertThat(after.version()).isEqualTo(product.version() + (changed ? 1 : 0));
        assertThat(events(product.productId())).hasSize((int) after.version());
        boolean everListed = from == ACTIVE || from == INACTIVE || after.status() == ACTIVE
                || (from == ARCHIVED && product.listedAt() != null);
        assertThat(after.listedAt()).isEqualTo(everListed ? NOW_STORED : null);
    }

    @Test
    void listingTimeIsThatOfTheLatestListing() {
        String id = newProduct(ACTIVE, 100).productId();
        CatalogService later = catalogAt(Clock.offset(CLOCK, HOUR));

        assertThat(later.changeStatus(id, version(id), ACTIVE).listedAt()).isEqualTo(NOW_STORED);
        assertThat(later.changeStatus(id, version(id), INACTIVE).listedAt()).isEqualTo(NOW_STORED);
        assertThat(later.changeStatus(id, version(id), ACTIVE).listedAt()).isEqualTo(NOW_STORED.plus(HOUR));
    }

    @Test
    void buyersSeeOnlyActiveSkusOfActiveProducts() {
        ProductSnapshot product = newProduct(ACTIVE, 100, 200);
        String id = product.productId();
        String first = product.skus().get(0).skuId();
        String second = product.skus().get(1).skuId();

        ProductSnapshot oneLeft = changeSkuStatus(first, SkuStatus.INACTIVE);
        assertThat(oneLeft.version()).isEqualTo(product.version() + 1);
        assertThat(oneLeft.listedSkus()).extracting(SkuSnapshot::skuId).containsExactly(second);
        assertThat(catalog.findSkus(List.of(first, second)))
                .allSatisfy(offer -> assertThat(offer.available()).isEqualTo(offer.sku().skuId().equals(second)));

        assertRefused(Reason.LAST_ACTIVE_SKU, () -> changeSkuStatus(second, SkuStatus.INACTIVE));
        changeStatus(id, INACTIVE);
        assertThat(changeSkuStatus(second, SkuStatus.INACTIVE).listedSkus()).isEmpty();
        assertRefused(Reason.NO_ACTIVE_SKU, () -> changeStatus(id, ACTIVE));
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
                catalog.updateProduct(id, 1, category, "新名稱", "新描述", null, IMAGES),
                catalog.addSku(id, 2, sku(newId("sku"), "紅色", 500)),
                catalog.updateSku(skuId, 3, "CODE-" + id, color("黑色"), null),
                catalog.changePrice(skuId, 4, Money.twd(700)),
                catalog.changeSkuStatus(skuId, 5, SkuStatus.INACTIVE),
                catalog.changeStatus(id, 6, ACTIVE),
                catalog.changeStatus(id, 7, INACTIVE));

        // Repeating the current values is not a change.
        catalog.updateProduct(id, 8, category, " 新名稱 ", "新描述", "  ", IMAGES);
        catalog.updateSku(skuId, 8, "CODE-" + id, color("黑色"), null);
        catalog.changeSkuStatus(skuId, 8, SkuStatus.INACTIVE);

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
            changePrice(product.skus().getFirst().skuId(), 900);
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
                new Category(root, null, name(root), List.of(root), 1),
                new Category(child, root, name(child), List.of(root, child), 1),
                new Category(grandchild, child, name(grandchild), List.of(root, child, grandchild), 1));
        assertThat(newProductIn(grandchild).categoryPath()).containsExactly(root, child, grandchild);
        assertRefused(Reason.CATEGORY_NOT_FOUND, () -> newCategory("cat_unknown"));
        assertRefused(Reason.CATEGORY_NOT_FOUND, () -> newProductIn("cat_unknown"));
    }

    @Test
    void unknownProductsAndSkusAreRefused() {
        assertRefused(Reason.PRODUCT_NOT_FOUND, () -> catalog.changeStatus("prd_unknown", 1, ACTIVE));
        assertRefused(Reason.SKU_NOT_FOUND, () -> catalog.changePrice("sku_unknown", 1, Money.twd(100)));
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
    void sampleDataIsLoadedOnlyIntoAnEmptyCatalogAllOrNothing() throws Exception {
        emptyCatalog();
        // Fails the load at one product, half way through.
        JDBC.sql("""
                CREATE FUNCTION mercato_catalog.refuse() RETURNS trigger LANGUAGE plpgsql
                    AS $$ BEGIN RAISE EXCEPTION 'refused'; END $$
                """).update();
        JDBC.sql("""
                CREATE TRIGGER refuse BEFORE INSERT ON mercato_catalog.product FOR EACH ROW
                    WHEN (NEW.product_id = 'prd_wired_earphones') EXECUTE FUNCTION mercato_catalog.refuse()
                """).update();
        SampleDataLoader loader = new SampleDataLoader(catalog, JSON, TRANSACTIONS);

        assertThatThrownBy(() -> loader.run(null)).isInstanceOf(DataAccessException.class);
        assertThat(catalog.listCategories()).isEmpty();
        assertThat(JDBC.sql("SELECT count(*) FROM mercato_outbox.outbox_events").query(Long.class).single()).isZero();

        JDBC.sql("DROP FUNCTION mercato_catalog.refuse() CASCADE").update();
        loader.run(null);
        List<ProductSnapshot> loaded = catalog.findProducts(catalog.listProductIds("", 10_000));
        loader.run(null);

        assertThat(catalog.findProducts(catalog.listProductIds("", 10_000))).isEqualTo(loaded).hasSize(15);
        assertThat(loaded).extracting(ProductSnapshot::status).contains(DRAFT, ACTIVE, INACTIVE);
        assertThat(loaded).allSatisfy(product -> assertThat(product.images()).isNotEmpty());
        assertThat(loaded).extracting(ProductSnapshot::brand).contains("Aurio", (String) null);
        assertThat(loaded).anySatisfy(product -> assertThat(product.listedSkus()).hasSizeGreaterThan(1));
        assertThat(loaded).anySatisfy(product -> assertThat(product.skus())
                .extracting(SkuSnapshot::specName).contains("黑色 / 128GB"));
        assertThat(loaded).anySatisfy(product -> assertThat(product.skus())
                .extracting(SkuSnapshot::status).contains(SkuStatus.ACTIVE, SkuStatus.INACTIVE));
        assertThat(loaded).anySatisfy(product -> assertThat(product.categoryPath()).hasSize(3));
    }

    private static void emptyCatalog() {
        JDBC.sql("""
                TRUNCATE mercato_catalog.product_image, mercato_catalog.sku, mercato_catalog.product,
                         mercato_catalog.category, mercato_outbox.outbox_events
                """).update();
    }

    private ProductSnapshot newProduct(ProductStatus status, long... prices) {
        String id = newId("prd");
        List<NewSku> skus = IntStream.range(0, prices.length)
                .mapToObj(i -> sku(newId("sku"), "規格" + i, prices[i]))
                .toList();
        ProductSnapshot product = catalog.createProduct(product(id, newCategory(null), skus));
        if (status == ARCHIVED) {
            return changeStatus(id, ARCHIVED);
        }
        if (status != DRAFT) {
            product = changeStatus(id, ACTIVE);
        }
        return status == INACTIVE ? changeStatus(id, INACTIVE) : product;
    }

    private ProductSnapshot newProductIn(String categoryId) {
        return catalog.createProduct(product(newId("prd"), categoryId, List.of()));
    }

    private static NewProduct product(String id, String categoryId, List<NewSku> skus) {
        return new NewProduct(id, SELLER, categoryId, "商品", "", null, IMAGES, skus);
    }

    private String newCategory(String parentId) {
        String id = newId("cat");
        catalog.createCategory(new NewCategory(id, parentId, name(id)));
        return id;
    }

    private static String name(String categoryId) {
        return "分類 " + categoryId;
    }

    private long version(String productId) {
        return read(productId).version();
    }

    private String productOf(String skuId) {
        return JDBC.sql("SELECT product_id FROM mercato_catalog.sku WHERE sku_id = ?")
                .param(skuId).query(String.class).single();
    }

    private ProductSnapshot changeStatus(String productId, ProductStatus status) {
        return catalog.changeStatus(productId, version(productId), status);
    }

    private ProductSnapshot changePrice(String skuId, long price) {
        return catalog.changePrice(skuId, version(productOf(skuId)), Money.twd(price));
    }

    private ProductSnapshot changeSkuStatus(String skuId, SkuStatus status) {
        return catalog.changeSkuStatus(skuId, version(productOf(skuId)), status);
    }

    private ProductSnapshot changePriceRetrying(String skuId, long price) {
        while (true) {
            try {
                return changePrice(skuId, price);
            } catch (CatalogException ex) {
                if (ex.reason() != Reason.VERSION_CONFLICT) {
                    throw ex;
                }
            }
        }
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

    /** The SKU ID doubles as the code, which is therefore unique. */
    private static NewSku sku(String skuId, String color, long price) {
        return sku(skuId, color, skuId, price);
    }

    private static NewSku sku(String skuId, String color, String code, long price) {
        return new NewSku(skuId, code, color(color), null, null, Money.twd(price));
    }

    private static SkuSnapshot skuSnapshot(String skuId, String color, long price) {
        return new SkuSnapshot(
                skuId, SELLER, color, SkuStatus.ACTIVE, price, "TWD", 1, skuId, color(color), null);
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

package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.Category;
import io.github.joe830507.mercato.catalog.api.NewCategory;
import io.github.joe830507.mercato.catalog.api.NewProduct;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductImage;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuAttribute;
import io.github.joe830507.mercato.catalog.api.SkuSnapshot;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.eventenvelope.Money;
import io.github.joe830507.mercato.libs.outbox.EventConsumer;
import io.github.joe830507.mercato.libs.outbox.InProcessEventPublisher;
import io.github.joe830507.mercato.libs.outbox.OutboxRelay;
import io.github.joe830507.mercato.libs.outbox.OutboxReplayService;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.github.joe830507.mercato.search.api.ProductHit;
import io.github.joe830507.mercato.search.api.ProductPage;
import io.github.joe830507.mercato.search.api.ProductQuery;
import io.github.joe830507.mercato.search.api.SearchModuleApi;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** Catalog changes, their events, the search index and the buyer API working together. */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mercato.sample-data.enabled=true",
                "mercato.outbox.relay-scheduling-enabled=false",
                "mercato.outbox.max-auto-retries=0",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.logging.export.otlp.enabled=false"
        }
)
class CatalogSearchIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    private static final List<ProductImage> IMAGES =
            List.of(new ProductImage("https://images.example.com/main.jpg", true));

    @LocalServerPort
    private int port;

    @Autowired
    private CatalogModuleApi catalog;

    @Autowired
    private SearchModuleApi search;

    @Autowired
    private InventoryModuleApi inventory;

    @Autowired
    private OutboxRelay relay;

    @Autowired
    private OutboxReplayService replay;

    @Autowired
    private InProcessEventPublisher publisher;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper json;

    /** Subscribed after the indexer, so it fails after the index has already been updated. */
    private final AtomicReference<EventConsumer> laterConsumer = new AtomicReference<>(event -> { });

    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeEach
    void deliverSampleData() {
        publisher.subscribe(EventTopics.CATALOG_EVENTS_V1, event -> laterConsumer.get().accept(event));
        deliverEvents();
    }

    /** I12: what buyers can find is exactly what the catalog lists. */
    @AfterEach
    void indexMatchesCatalog() {
        laterConsumer.set(event -> { });
        deliverEvents();
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM mercato_outbox.outbox_events WHERE status <> 'PUBLISHED'", Long.class)).isZero();

        List<ProductSnapshot> listed = new ArrayList<>();
        for (String id : catalog.listProductIds("", 100_000)) {
            ProductSnapshot product = catalog.findProducts(List.of(id)).getFirst();
            if (!product.listedSkus().isEmpty()) {
                listed.add(product);
            }
        }
        Set<String> inStock = inventory.findInStockSkuIds(listed.stream()
                .flatMap(p -> p.listedSkus().stream()).map(SkuSnapshot::skuId).toList());
        assertThat(findAll(null)).containsExactlyInAnyOrderElementsOf(listed.stream()
                .map(p -> new ProductHit(p.productId(), p.categoryId(), p.title(), p.brand(),
                        p.images().stream().filter(ProductImage::primary).map(ProductImage::url)
                                .findFirst().orElse(null),
                        p.listedSkus().stream().mapToLong(SkuSnapshot::priceMinor).min().orElseThrow(),
                        p.listedSkus().stream().mapToLong(SkuSnapshot::priceMinor).max().orElseThrow(), "TWD",
                        p.listedSkus().stream().anyMatch(sku -> inStock.contains(sku.skuId()))))
                .toList());
        assertThat(jdbc.queryForList("SELECT category_id || ':' || version || ':' || name"
                + " FROM mercato_search.category_index WHERE NOT deleted", String.class))
                .containsExactlyInAnyOrderElementsOf(catalog.listCategories().stream()
                        .map(c -> c.categoryId() + ":" + c.version() + ":" + c.name())
                        .toList());
        assertThat(jdbc.queryForList("SELECT product_id || ':' || version FROM mercato_search.product_index", String.class))
                .containsExactlyInAnyOrderElementsOf(jdbc.queryForList(
                        "SELECT product_id || ':' || version FROM mercato_catalog.product", String.class));
    }

    @Test
    void buyerSearchesByKeywordCategoryAndPrice() throws Exception {
        assertThat(searchIds("?keyword=" + encode("耳機")))
                .contains("prd_bt_headphones", "prd_wired_earphones", "prd_gaming_headset")
                .doesNotContain("prd_old_headphones", "prd_next_headphones", "prd_bt_speaker");
        // cat_electronics is two levels above cat_headphones.
        assertThat(searchIds("?categoryId=cat_electronics&keyword=" + encode("藍牙") + "&sort=PRICE_ASC"))
                .containsExactly("prd_bt_speaker", "prd_bt_headphones");
        assertThat(searchIds("?categoryId=cat_headphones&minPriceMinor=39000&maxPriceMinor=189000&sort=PRICE_DESC"))
                .containsExactly("prd_gaming_headset", "prd_wired_earphones");
        assertThat(searchIds("?categoryId=cat_unknown")).isEmpty();
        assertThat(searchIds("?keyword=&size=100")).isEqualTo(searchIds("?size=100")).isNotEmpty();
    }

    @Test
    void buyerSearchesByBrandAndByCategoryName() throws Exception {
        assertThat(searchIds("?brand=" + encode("  ａｕｒｉｏ ")))
                .containsExactlyInAnyOrder("prd_bt_headphones", "prd_wired_earphones");
        assertThat(searchIds("?brand=Auri")).isEmpty();
        assertThat(searchIds("?keyword=aurio"))
                .containsExactlyInAnyOrder("prd_bt_headphones", "prd_wired_earphones");
        // Neither title, brand nor SKU values have the words: only the categories two and one levels up do.
        assertThat(searchIds("?keyword=" + encode("影音設備") + "&brand=Sonata"))
                .containsExactlyInAnyOrder("prd_bt_speaker", "prd_soundbar");

        JsonNode hit = get("/api/v1/search/products?brand=Aurio&sort=PRICE_ASC&size=1", 200).get("items").get(0);
        assertThat(hit.propertyNames()).containsExactlyInAnyOrder("productId", "categoryId", "title", "brand",
                "primaryImageUrl", "minPriceMinor", "maxPriceMinor", "currency", "inStock");
        assertThat(hit.get("brand").asString()).isEqualTo("Aurio");
        assertThat(hit.get("primaryImageUrl").asString()).startsWith("https://");
        JsonNode unbranded = get("/api/v1/search/products?keyword=" + encode("收納箱"), 200).get("items").get(0);
        assertThat(unbranded.get("brand").isNull()).isTrue();
    }

    @Test
    void searchShowsWhetherAnyListedSkuIsInStock() throws Exception {
        String id = newProduct("庫存商品");
        deliverEvents();
        assertThat(findAll("庫存商品")).extracting(ProductHit::inStock).containsExactly(false);

        stock(id + "_b", 1);

        // Stock is read at search time: no catalog event is needed.
        assertThat(findAll("庫存商品")).extracting(ProductHit::inStock).containsExactly(true);
        stock(id + "_b", -1);
        assertThat(findAll("庫存商品")).extracting(ProductHit::inStock).containsExactly(false);
    }

    @Test
    void failingStockQueryIsReportedAsUnavailable() throws Exception {
        jdbc.execute("ALTER TABLE mercato_inventory.stock RENAME TO unavailable");
        try {
            JsonNode problem = get("/api/v1/search/products?keyword=" + encode("耳機"), 503);

            assertThat(problem.get("type").asString())
                    .isEqualTo("https://mercato.dev/problems/service-unavailable");
            assertThat(problem.get("title").asString()).isEqualTo("Service Unavailable");
            assertThat(problem.get("status").asInt()).isEqualTo(503);
            assertThat(problem.get("code").asString()).isEqualTo("SERVICE_UNAVAILABLE");
            assertThat(problem.get("detail").asString()).isEqualTo("Stock information is currently unavailable");
            assertThat(problem.get("correlationId").asString()).isNotBlank();
            assertThat(problem.get("details").isObject()).isTrue();
        } finally {
            jdbc.execute("ALTER TABLE mercato_inventory.unavailable RENAME TO stock");
        }
    }

    @Test
    void categoryChangesReachTheSearchAfterDelivery() throws Exception {
        String categoryId = "cat_" + UUID.randomUUID();
        Category created = catalog.createCategory(new NewCategory(categoryId, "cat_home", "寵物用品"));
        String id = "prd_" + UUID.randomUUID();
        catalog.createProduct(new NewProduct(
                id, "sel_self_operated", categoryId, "飼料碗", "", null, IMAGES, List.of(newSku(id + "_a", "甲", 100))));
        changeStatus(id, ProductStatus.ACTIVE);
        deliverEvents();
        assertThat(findAll("寵物用品")).extracting(ProductHit::productId).containsExactly(id);

        catalog.renameCategory(categoryId, created.version(), "毛孩用品");
        deliverEvents();
        assertThat(findAll("寵物用品")).isEmpty();
        assertThat(findAll("毛孩用品")).extracting(ProductHit::productId).containsExactly(id);

        catalog.updateProduct(id, version(id), "cat_storage", "飼料碗", "", null, IMAGES);
        catalog.deleteCategory(categoryId, created.version() + 1);
        deliverEvents();
        assertThat(findAll("毛孩用品")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT deleted FROM mercato_search.category_index WHERE category_id = ?",
                Boolean.class, categoryId)).isTrue();

        search.rebuildIndex();
        assertThat(findAll("毛孩用品")).isEmpty();
    }

    @Test
    void rebuildRestoresCategoryNames() throws Exception {
        jdbc.execute("TRUNCATE mercato_search.category_index, mercato_search.product_index");

        search.rebuildIndex();

        assertThat(searchIds("?keyword=" + encode("影音設備") + "&brand=Sonata")).hasSize(2);
    }

    @Test
    void buyerPagesThroughResults() throws Exception {
        List<String> paged = new ArrayList<>();
        String next = "";
        while (next != null) {
            JsonNode page = get("/api/v1/search/products?categoryId=cat_electronics&sort=NEWEST&size=3" + next, 200);
            page.get("items").forEach(item -> paged.add(item.get("productId").asString()));
            next = page.get("nextCursor").isNull() ? null : "&cursor=" + page.get("nextCursor").asString();
        }

        assertThat(paged).hasSize(8).doesNotHaveDuplicates();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "size=0", "size=101", "size=x", "sort=BEST", "minPriceMinor=-1", "minPriceMinor=1.5",
        "minPriceMinor=200&maxPriceMinor=100", "maxPriceMinor=99999999999999999999", "cursor=x", "categoryId=%00",
        "categoryId=%09", "keyword=%00", "keyword=a%0A", "brand=%00", "brand=%7F"
    })
    void invalidInputIsAClientError(String query) throws Exception {
        JsonNode problem = get("/api/v1/search/products?" + query, 400);

        assertInvalidRequest(problem);
    }

    @ParameterizedTest
    @ValueSource(strings = {"keyword=%zz", "keyword=%", "keyword=%FF", "categoryId=%zz", "size=%zz", "other=%zz"})
    void malformedPercentEncodingIsAClientError(String query) throws Exception {
        RawHttp.Response response = RawHttp.get(port, "/api/v1/search/products?" + query, Map.of());

        assertThat(response.status()).as(response.body()).isEqualTo(400);
        assertThat(response.contentType()).startsWith("application/problem+json");
        assertInvalidRequest(json.readTree(response.body()));
    }

    private static void assertInvalidRequest(JsonNode problem) {
        assertThat(problem.get("type").asString()).isEqualTo("https://mercato.dev/problems/invalid-request");
        assertThat(problem.get("title").asString()).isEqualTo("Bad Request");
        assertThat(problem.get("status").asInt()).isEqualTo(400);
        assertThat(problem.get("detail").asString()).isNotBlank();
        assertThat(problem.get("code").asString()).isEqualTo("INVALID_REQUEST");
        assertThat(problem.get("correlationId").asString()).isNotBlank();
        assertThat(problem.get("details").isObject()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"%", "_", "\\", "'", "\"", "😀", "' OR 'zz'='zz"})
    void unusualKeywordsAreHarmless(String keyword) throws Exception {
        assertThat(searchIds("?keyword=" + encode(keyword))).isEmpty();
    }

    @Test
    void overlongKeywordIsAClientError() throws Exception {
        get("/api/v1/search/products?keyword=" + encode("耳".repeat(101)), 400);
        get("/api/v1/search/products?keyword=" + encode("耳".repeat(100)), 200);
    }

    @Test
    void productDetailShowsListedSkusOnly() throws Exception {
        JsonNode grinder = get("/api/v1/products/prd_coffee_grinder", 200);

        assertThat(grinder.get("title").asString()).isEqualTo("手搖咖啡磨豆機");
        assertThat(grinder.get("skus")).hasSize(1);
        JsonNode sku = grinder.get("skus").get(0);
        assertThat(sku.get("skuId").asString()).isEqualTo("sku_coffee_grinder_std");
        assertThat(sku.get("sellerId").asString()).isEqualTo("sel_self_operated");
        assertThat(sku.get("priceMinor").asLong()).isEqualTo(148_000);
        assertThat(sku.get("currency").asString()).isEqualTo("TWD");
        assertThat(sku.get("priceVersion").asLong()).isEqualTo(1);
        assertThat(sku.get("specName").asString()).isEqualTo("標準");
    }

    @Test
    void productDetailShowsBrandImagesAndAttributesButNoSkuCode() throws Exception {
        JsonNode headphones = get("/api/v1/products/prd_bt_headphones", 200);

        assertThat(headphones.get("brand").asString()).isEqualTo("Aurio");
        assertThat(headphones.get("images")).isEqualTo(json.readTree("""
                [{"url": "https://images.example.com/prd_bt_headphones/main.jpg", "primary": true},
                 {"url": "https://images.example.com/prd_bt_headphones/side.jpg", "primary": false}]
                """));
        JsonNode sku = headphones.get("skus").get(0);
        assertThat(sku.propertyNames()).containsExactlyInAnyOrder("skuId", "sellerId", "specName", "attributes",
                "imageUrl", "priceMinor", "currency", "priceVersion");
        assertThat(sku.get("attributes")).isEqualTo(json.readTree("""
                [{"name": "顏色", "value": "曜石黑"}]
                """));
        assertThat(sku.get("imageUrl").isNull()).isTrue();
        assertThat(get("/api/v1/products/prd_storage_box", 200).get("brand").isNull()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"prd_bt_headphones", "prd_unknown"})
    void productDetailIsNeverCached(String productId) throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/products/" + productId))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.headers().firstValue("Cache-Control"))
                .hasValueSatisfying(value -> assertThat(value).contains("no-store"));
    }

    @Test
    void categoriesCarryTheirVersionParentsFirst() throws Exception {
        JsonNode categories = get("/api/v1/products/categories", 200);

        assertThat(categories).hasSize(11);
        assertThat(categories.get(0).propertyNames())
                .containsExactlyInAnyOrder("categoryId", "parentId", "name", "version");
        assertThat(categories.get(0).get("version").asLong()).isEqualTo(1);
        assertThat(categories.get(0).get("parentId").isNull()).isTrue();
    }

    @Test
    void archivedProductsAreInvisibleToBuyers() throws Exception {
        String id = newProduct("封存商品");
        deliverEvents();

        changeStatus(id, ProductStatus.ARCHIVED);

        get("/api/v1/products/" + id, 404);
        deliverEvents();
        assertThat(findAll("封存商品")).isEmpty();
    }

    @Test
    void hiddenProductsLookExactlyLikeMissingOnes() throws Exception {
        for (String id : List.of("prd_old_headphones", "prd_next_headphones", "prd_unknown", "not%20an%20id")) {
            ObjectNode problem = (ObjectNode) get("/api/v1/products/" + id, 404);

            assertThat(problem.remove("correlationId").asString()).isNotBlank();
            assertThat(problem).isEqualTo(json.readTree("""
                    {"type": "https://mercato.dev/problems/not-found", "title": "Not Found", "status": 404,
                     "detail": "Product not found", "code": "NOT_FOUND", "details": {}}
                    """));
        }
    }

    @Test
    void delistingHidesTheProductAtOnceAndTheSearchResultAfterDelivery() throws Exception {
        String id = newProduct("待下架商品");
        deliverEvents();
        assertThat(findAll("待下架商品")).hasSize(1);

        changeStatus(id, ProductStatus.INACTIVE);

        get("/api/v1/products/" + id, 404);
        assertThat(findAll("待下架商品")).hasSize(1);
        deliverEvents();
        assertThat(findAll("待下架商品")).isEmpty();
    }

    @Test
    void everyKindOfChangeReachesTheIndex() {
        String id = newProduct("原名");
        String sku = id + "_a";
        deliverEvents();

        catalog.updateProduct(id, version(id), "cat_kitchen", "改名", "", null, IMAGES);
        changePrice(id, sku, 700);
        deliverEvents();
        assertThat(findAll("原名")).isEmpty();
        assertThat(findAll("改名")).containsExactly(hit(id, 200, 700));

        catalog.changeSkuStatus(id + "_b", version(id), SkuStatus.INACTIVE);
        deliverEvents();
        assertThat(findAll("改名")).containsExactly(hit(id, 700, 700));

        // A listed product keeps one active SKU, so the way to hide it is to delist it.
        changeStatus(id, ProductStatus.INACTIVE);
        catalog.changeSkuStatus(sku, version(id), SkuStatus.INACTIVE);
        deliverEvents();
        assertThat(findAll("改名")).isEmpty();
    }

    @Test
    void crashesAroundTheIndexUpdateLoseNothing() {
        String id = newProduct("中斷商品");
        // After the index update was committed, but before the event is marked as published.
        laterConsumer.set(event -> {
            throw new IllegalStateException("crash");
        });
        deliverEvents();
        assertThat(findAll("中斷商品")).isEmpty(); // only the draft's event was tried, and it now blocks the rest
        String other = newProduct("其他商品");
        laterConsumer.set(event -> { });
        deliverEvents();
        assertThat(findAll("其他商品")).extracting(ProductHit::productId).containsExactly(other);
        assertThat(findAll("中斷商品")).isEmpty();

        replayFailed(id);
        deliverEvents();

        assertThat(findAll("中斷商品")).extracting(ProductHit::productId).containsExactly(id);
    }

    @Test
    void failedIndexUpdateRollsBackAndSucceedsOnReplay() {
        String id = newProduct("失敗商品");
        jdbc.execute("ALTER TABLE mercato_search.product_index RENAME TO unavailable");
        try {
            deliverEvents();
        } finally {
            jdbc.execute("ALTER TABLE mercato_search.unavailable RENAME TO product_index");
        }
        assertThat(findAll("失敗商品")).isEmpty();

        replayFailed(id);
        deliverEvents();

        assertThat(findAll("失敗商品")).hasSize(1);
    }

    @Test
    void rebuildsWhileProductsKeepChanging() throws Exception {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            ids.add(newProduct("重建商品"));
        }
        deliverEvents();
        jdbc.execute("TRUNCATE mercato_search.product_index");

        try (ExecutorService executor = Executors.newFixedThreadPool(3)) {
            Future<?> changes = executor.submit(() -> {
                for (int round = 1; round <= 5; round++) {
                    for (String id : ids) {
                        changePrice(id, id + "_a", 1_000L * round);
                        changeStatus(id, round % 2 == 0 ? ProductStatus.ACTIVE : ProductStatus.INACTIVE);
                    }
                    newProduct("重建商品");
                }
            });
            Future<?> delivery = executor.submit(() -> {
                while (!changes.isDone()) {
                    relay.pollOnce();
                }
            });
            Future<?> rebuilds = executor.submit(() -> {
                do {
                    search.rebuildIndex();
                } while (!changes.isDone());
            });
            changes.get();
            delivery.get();
            rebuilds.get();
        }
        // indexMatchesCatalog checks the outcome.
    }

    @Test
    void searchKeepsAnsweringDuringARebuild() throws Exception {
        List<ProductHit> before = findAll(null);
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Future<?> rebuilds = executor.submit(() -> {
                for (int i = 0; i < 20; i++) {
                    search.rebuildIndex();
                }
            });
            do {
                assertThat(findAll(null)).isEqualTo(before);
            } while (!rebuilds.isDone());
            rebuilds.get();
        }
    }

    @Test
    void refusedChangeSendsNoEvent() {
        long events = jdbc.queryForObject("SELECT count(*) FROM mercato_outbox.outbox_events", Long.class);

        assertThatThrownBy(() -> changePrice("prd_bt_speaker", "sku_bt_speaker_red", 150))
                .isInstanceOf(IllegalArgumentException.class);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM mercato_outbox.outbox_events", Long.class))
                .isEqualTo(events);
    }

    private static ProductHit hit(String id, long minPrice, long maxPrice) {
        return new ProductHit(id, "cat_kitchen", "改名", null, IMAGES.getFirst().url(), minPrice, maxPrice, "TWD", false);
    }

    private void stock(String skuId, int delta) {
        inventory.adjustStock(new StockAdjustment("adj_" + UUID.randomUUID(), "sel_self_operated", skuId, delta, "test stock", "acc_staff", "test"));
    }

    private String newProduct(String title) {
        String id = "prd_" + UUID.randomUUID();
        catalog.createProduct(new NewProduct(
                id, "sel_self_operated", "cat_storage", title, "", null, IMAGES,
                List.of(newSku(id + "_a", "甲", 100), newSku(id + "_b", "乙", 200))));
        changeStatus(id, ProductStatus.ACTIVE);
        return id;
    }

    private static NewSku newSku(String skuId, String color, long price) {
        return new NewSku(skuId, skuId.substring(skuId.length() - 38), List.of(new SkuAttribute("顏色", color)),
                null, null, Money.twd(price));
    }

    private long version(String productId) {
        return catalog.findProducts(List.of(productId)).getFirst().version();
    }

    private void changeStatus(String productId, ProductStatus status) {
        catalog.changeStatus(productId, version(productId), status);
    }

    private void changePrice(String productId, String skuId, long price) {
        catalog.changePrice(skuId, version(productId), Money.twd(price));
    }

    private void deliverEvents() {
        while (relay.pollOnce() > 0) {
            // Keep going until nothing is deliverable.
        }
    }

    private void replayFailed(String productId) {
        jdbc.queryForList("SELECT event_id FROM mercato_outbox.outbox_events"
                        + " WHERE status = 'FAILED' AND partition_key = ?", UUID.class, productId)
                .forEach(eventId -> replay.replay(eventId));
    }

    private List<ProductHit> findAll(String keyword) {
        List<ProductHit> found = new ArrayList<>();
        String cursor = null;
        do {
            ProductPage page = search.search(new ProductQuery(keyword, null, null, null, null, null, 100, cursor));
            found.addAll(page.items());
            cursor = page.nextCursor();
        } while (cursor != null);
        return found;
    }

    private List<String> searchIds(String query) throws Exception {
        List<String> ids = new ArrayList<>();
        get("/api/v1/search/products" + query, 200).get("items")
                .forEach(item -> ids.add(item.get("productId").asString()));
        return ids;
    }

    private JsonNode get(String path, int expectedStatus) throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s: %s", path, response.body()).isEqualTo(expectedStatus);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(type -> assertThat(type)
                .startsWith(expectedStatus == 200 ? "application/json" : "application/problem+json"));
        return json.readTree(response.body());
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}

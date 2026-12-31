package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.NewProduct;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductImage;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuAttribute;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.eventenvelope.Money;
import io.github.joe830507.mercato.libs.outbox.InProcessEventPublisher;
import io.github.joe830507.mercato.libs.outbox.OutboxBacklogMetrics;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import io.github.joe830507.mercato.libs.outbox.OutboxRelay;
import io.github.joe830507.mercato.libs.outbox.OutboxStatus;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.github.joe830507.mercato.search.api.SearchModuleApi;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * From a change in the admin APIs or the catalog module, through the outbox, to what buyers find,
 * and the metrics that watch that path.
 */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "mercato.outbox.max-auto-retries=0",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.opentelemetry.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + TestTokens.BUYER_ISSUER,
                "mercato.security.staff.issuer-uri=" + TestTokens.STAFF_ISSUER,
                "mercato.security.authorization-source=database"
        }
)
@Import(TestTokens.Decoders.class)
class CatalogSyncIntegrationTest {

    private static final String CATEGORIES = "/api/v1/admin/catalog/categories";
    private static final String PRODUCTS = "/api/v1/admin/catalog/products";
    private static final String SEARCH = "/api/v1/search/products";
    private static final String DELAY = "mercato_search_index_delay_seconds";
    private static final List<ProductImage> IMAGES =
            List.of(new ProductImage("https://images.example.com/main.jpg", true));
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper json;

    @Autowired
    private CatalogModuleApi catalog;

    @Autowired
    private SearchModuleApi search;

    @Autowired
    private OutboxRelay relay;

    @Autowired
    private InProcessEventPublisher publisher;

    @Autowired
    private OutboxBacklogMetrics backlog;

    @Autowired
    private MeterRegistry meters;

    private String admin;

    @BeforeEach
    void setUp() {
        admin = UUID.randomUUID().toString();
        new AccountRows(jdbc).create(admin, "STAFF", "ACTIVE", "OPS_ADMIN");
    }

    @AfterEach
    void emptyOutbox() {
        jdbc.execute("TRUNCATE mercato_outbox.outbox_events, mercato_outbox.outbox_partitions");
    }

    @Test
    void searchFollowsCategoryAndProductChangesThroughTheOutbox() throws Exception {
        String name = word();
        String categoryId = createCategory(name);
        String title = word();
        String id = createListedProduct(categoryId, title, 100);
        assertThat(searchIds("keyword=" + encode(title))).isEmpty(); // nothing before delivery
        deliverEvents();
        assertThat(searchIds("keyword=" + encode(title))).containsExactly(id);
        assertThat(searchIds("keyword=" + encode(name))).containsExactly(id);

        String renamed = word();
        renameCategory(categoryId, 1, renamed);
        assertThat(searchIds("keyword=" + encode(name))).containsExactly(id);
        deliverEvents();
        assertThat(searchIds("keyword=" + encode(name))).isEmpty();
        assertThat(searchIds("keyword=" + encode(renamed))).containsExactly(id);

        String newTitle = word();
        String other = createCategory(word());
        updateProduct(id, other, newTitle);
        deliverEvents();
        assertThat(searchIds("keyword=" + encode(title))).isEmpty();
        assertThat(searchIds("keyword=" + encode(newTitle))).containsExactly(id);
        assertThat(searchIds("keyword=" + encode(renamed))).isEmpty();
        assertThat(searchIds("categoryId=" + other)).containsExactly(id);

        deleteCategory(categoryId, 2);
        catalog.changePrice(id + "_a", version(id), Money.twd(900));
        deliverEvents();
        assertThat(searchResults("keyword=" + encode(newTitle)).get(0).get("minPriceMinor").asLong()).isEqualTo(900);
        assertThat(categoryRows(categoryId)).containsExactly("3:true:" + renamed);

        send("POST", PRODUCTS + "/" + id + "/unpublish", TestTokens.staff(admin),
                Map.of("expectedVersion", version(id), "reason", "依工單下架商品"), 200);
        deliverEvents();
        assertThat(searchIds("keyword=" + encode(newTitle))).isEmpty();
    }

    @Test
    void categoryEventsDeliveredOutOfOrderEndInTheLatestState() throws Exception {
        String first = word();
        String second = word();
        String third = word();
        // Every order of: create, two renames and, for the deleted category, the deletion.
        for (List<Integer> order : permutations(List.of(0, 1, 2))) {
            String categoryId = createCategory(first);
            renameCategory(categoryId, 1, second);
            renameCategory(categoryId, 2, third);
            List<OutboxEvent> events = events(categoryId);
            assertThat(events).hasSize(3);
            String title = word();
            String id = createListedProduct(categoryId, title, 100);

            // The product arrives before its category: it can be filtered, but not yet found by the name.
            events(id).forEach(publisher::publish);
            assertThat(searchIds("categoryId=" + categoryId)).containsExactly(id);
            order.forEach(index -> publisher.publish(events.get(index)));

            assertThat(categoryRows(categoryId)).as("order %s", order).containsExactly("3:false:" + third);
            assertThat(searchIds("categoryId=" + categoryId + "&keyword=" + encode(third))).containsExactly(id);
            assertThat(searchIds("categoryId=" + categoryId + "&keyword=" + encode(second))).isEmpty();
            // Only one category may have a name, so make way for the next round.
            renameCategory(categoryId, 3, word());
        }
        for (List<Integer> order : permutations(List.of(0, 1, 2, 3))) {
            String categoryId = createCategory(first);
            renameCategory(categoryId, 1, second);
            renameCategory(categoryId, 2, third);
            deleteCategory(categoryId, 3);
            List<OutboxEvent> events = events(categoryId);
            assertThat(events).hasSize(4);

            order.forEach(index -> publisher.publish(events.get(index)));
            events.forEach(publisher::publish); // redelivery changes nothing

            // The tombstone stays, whichever older event arrives after it.
            assertThat(categoryRows(categoryId)).as("order %s", order)
                    .singleElement().asString().startsWith("4:true:");
        }
    }

    @Test
    void searchResultsAreTheSameAfterARebuild() throws Exception {
        String categoryName = word();
        String categoryId = createCategory(categoryName);
        String title = word();
        String repriced = createListedProduct(categoryId, title + "一", 300);
        String plain = createListedProduct(categoryId, title + "二", 100);
        String delisted = createListedProduct(categoryId, title + "三", 200);
        String archived = createListedProduct(categoryId, title + "四", 200);
        deliverEvents();
        String renamed = word();
        renameCategory(categoryId, 1, renamed);
        catalog.changePrice(repriced + "_a", version(repriced), Money.twd(500));
        catalog.changeStatus(delisted, version(delisted), ProductStatus.INACTIVE);
        catalog.changeStatus(archived, version(archived), ProductStatus.ARCHIVED);
        String removed = createCategory(word());
        deleteCategory(removed, 1);
        deliverEvents();

        List<String> queries = new ArrayList<>(List.of("size=100", "categoryId=" + categoryId,
                "keyword=" + encode(title), "keyword=" + encode(renamed), "keyword=" + encode(categoryName)));
        for (String sort : List.of("RELEVANCE", "NEWEST", "PRICE_ASC", "PRICE_DESC")) {
            queries.add("keyword=" + encode(title) + "&sort=" + sort);
        }
        Map<String, JsonNode> before = results(queries);
        assertThat(searchIds("keyword=" + encode(renamed) + "&sort=PRICE_ASC")).containsExactly(plain, repriced);
        long measured = delay().count();

        search.rebuildIndex();
        assertThat(results(queries)).isEqualTo(before);
        jdbc.execute("TRUNCATE mercato_search.product_index, mercato_search.category_index");
        search.rebuildIndex();

        assertThat(results(queries)).isEqualTo(before);
        assertThat(delay().count()).as("rebuilds are not measured").isEqualTo(measured);
    }

    @Test
    void backlogGaugesShowWhatIsStillPending() throws Exception {
        String catalogTopic = EventTopics.CATALOG_EVENTS_V1;
        backlog.sample();
        assertThat(pending(catalogTopic)).isZero();
        assertThat(oldest(catalogTopic)).isZero();
        // Known from the subscriptions, although nothing was ever written to it.
        assertThat(pending("mercato.inventory.commands.v1")).isZero();

        createCategory(word());
        createCategory(word());
        jdbc.update("UPDATE mercato_outbox.outbox_events SET created_at = ? WHERE sequence_id ="
                        + " (SELECT min(sequence_id) FROM mercato_outbox.outbox_events)",
                OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(2));
        assertThat(pending(catalogTopic)).as("read without sampling").isZero();
        backlog.sample();

        assertThat(pending(catalogTopic)).isEqualTo(2);
        assertThat(oldest(catalogTopic)).isCloseTo(120, within(30.0));
        deliverEvents();
        backlog.sample();
        assertThat(pending(catalogTopic)).isZero();
        assertThat(oldest(catalogTopic)).isZero();
    }

    @Test
    void failedEventsAreCountedPerTopic() throws Exception {
        String categoryId = createCategory(word());
        double catalogBefore = failed(EventTopics.CATALOG_EVENTS_V1);
        double orderBefore = failed(EventTopics.ORDER_EVENTS_V1);
        jdbc.update("UPDATE mercato_outbox.outbox_events SET schema_version = 99 WHERE aggregate_id = ?",
                categoryId);

        deliverEvents();

        assertThat(failed(EventTopics.CATALOG_EVENTS_V1)).isEqualTo(catalogBefore + 1);
        assertThat(failed(EventTopics.ORDER_EVENTS_V1)).isEqualTo(orderBefore);
    }

    @Test
    void indexDelayCountsFromTheEventToTheWrite() throws Exception {
        long count = delay().count();
        double total = delay().totalTime(TimeUnit.SECONDS);
        String categoryId = createCategory(word());
        // As if the event had been waiting for a minute.
        jdbc.update("UPDATE mercato_outbox.outbox_events SET occurred_at = ? WHERE aggregate_id = ?",
                OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(1), categoryId);

        deliverEvents();
        events(categoryId).forEach(publisher::publish);

        assertThat(delay().count()).as("the redelivery wrote nothing").isEqualTo(count + 1);
        assertThat(delay().totalTime(TimeUnit.SECONDS) - total).isCloseTo(60, within(30.0));
    }

    @Test
    void searchRequestsHaveAHistogramAndNoMeterIsTaggedWithAnId() throws Exception {
        String categoryId = createCategory(word());
        String id = createListedProduct(categoryId, word(), 100);
        deliverEvents();
        backlog.sample();
        searchResults("categoryId=" + categoryId);
        send("GET", "/api/v1/products/" + id, null, null, 200);
        renameCategory(categoryId, 1, word());

        Timer requests = meters.get("http.server.requests").tag("uri", SEARCH).timer();
        assertThat(Arrays.stream(requests.takeSnapshot().histogramCounts()).map(CountAtBucket::bucket))
                .contains((double) TimeUnit.MILLISECONDS.toNanos(300));
        assertThat(meters.getMeters().stream()
                .map(Meter::getId)
                .filter(meter -> meter.getName().startsWith("mercato_") || meter.getName().startsWith("http."))
                .flatMap(meter -> meter.getTags().stream())
                .map(Tag::getValue))
                .noneMatch(value -> value.contains(id) || value.contains(categoryId) || value.contains(admin)
                        || value.matches(".*(prd|sku|cat)_[0-9a-f]{8}.*|.*[0-9a-f]{8}-[0-9a-f]{4}-.*"));
    }

    private static String word() {
        return "詞" + UUID.randomUUID().toString().replace("-", "");
    }

    private String createCategory(String name) throws Exception {
        return send("POST", CATEGORIES, TestTokens.staff(admin), Map.of("name", name), 201)
                .get("categoryId").asString();
    }

    private void renameCategory(String categoryId, long expectedVersion, String name) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("expectedVersion", expectedVersion);
        send("PUT", CATEGORIES + "/" + categoryId, TestTokens.staff(admin), body, 200);
    }

    private void deleteCategory(String categoryId, long expectedVersion) throws Exception {
        send("DELETE", CATEGORIES + "/" + categoryId + "?expectedVersion=" + expectedVersion,
                TestTokens.staff(admin), null, 204);
    }

    private void updateProduct(String id, String categoryId, String title) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("title", title);
        body.put("description", "");
        body.put("categoryId", categoryId);
        body.put("brand", null);
        body.put("images", List.of(Map.of("url", IMAGES.getFirst().url(), "primary", true)));
        body.put("expectedVersion", version(id));
        send("PUT", PRODUCTS + "/" + id, TestTokens.staff(admin), body, 200);
    }

    private String createListedProduct(String categoryId, String title, long price) {
        String id = "prd_" + UUID.randomUUID();
        catalog.createProduct(new NewProduct(id, "sel_self_operated", categoryId, title, "", null, IMAGES,
                List.of(new NewSku(id + "_a", id.substring(4), List.of(new SkuAttribute("顏色", "黑")),
                        null, null, Money.twd(price)))));
        catalog.changeStatus(id, version(id), ProductStatus.ACTIVE);
        return id;
    }

    private long version(String productId) {
        return catalog.findProducts(List.of(productId)).getFirst().version();
    }

    private void deliverEvents() {
        while (relay.pollOnce() > 0) {
            // Keep going until nothing is deliverable.
        }
    }

    /** The stored events of one product or category, oldest first. */
    private List<OutboxEvent> events(String aggregateId) {
        return jdbc.query("SELECT *, payload::text AS body FROM mercato_outbox.outbox_events"
                + " WHERE aggregate_id = ? ORDER BY sequence_id", (row, number) -> new OutboxEvent(
                        row.getLong("sequence_id"), row.getObject("event_id", UUID.class),
                        row.getString("aggregate_type"), row.getString("aggregate_id"),
                        row.getString("partition_key"), row.getLong("aggregate_version"),
                        row.getString("event_type"), row.getInt("schema_version"), row.getString("topic"),
                        row.getString("idempotency_key"), row.getString("correlation_id"),
                        row.getString("causation_id"), row.getString("traceparent"), row.getString("body"),
                        OutboxStatus.PENDING, 0, null, null,
                        row.getObject("occurred_at", OffsetDateTime.class).toInstant(), null, null),
                aggregateId);
    }

    /** {@code version:deleted:name} of the indexed category. */
    private List<String> categoryRows(String categoryId) {
        return jdbc.queryForList("SELECT version || ':' || deleted || ':' || name"
                + " FROM mercato_search.category_index WHERE category_id = ?", String.class, categoryId);
    }

    private static List<List<Integer>> permutations(List<Integer> items) {
        if (items.isEmpty()) {
            return List.of(List.of());
        }
        List<List<Integer>> all = new ArrayList<>();
        for (Integer first : items) {
            for (List<Integer> rest : permutations(items.stream().filter(item -> !item.equals(first)).toList())) {
                List<Integer> order = new ArrayList<>(List.of(first));
                order.addAll(rest);
                all.add(order);
            }
        }
        return all;
    }

    private Timer delay() {
        return meters.get(DELAY).timer();
    }

    private double pending(String topic) {
        return meters.get(OutboxBacklogMetrics.PENDING_METRIC_NAME).tag("topic", topic).gauge().value();
    }

    private double oldest(String topic) {
        return meters.get(OutboxBacklogMetrics.OLDEST_PENDING_METRIC_NAME).tag("topic", topic).gauge().value();
    }

    private double failed(String topic) {
        return meters.get(OutboxRelay.FAILED_METRIC_NAME).tag("topic", topic).counter().count();
    }

    private Map<String, JsonNode> results(List<String> queries) throws Exception {
        Map<String, JsonNode> results = new LinkedHashMap<>();
        for (String query : queries) {
            results.put(query, searchResults(query));
        }
        return results;
    }

    private JsonNode searchResults(String query) throws Exception {
        return send("GET", SEARCH + "?" + query, null, null, 200).get("items");
    }

    private List<String> searchIds(String query) throws Exception {
        List<String> ids = new ArrayList<>();
        searchResults(query).forEach(item -> ids.add(item.get("productId").asString()));
        return ids;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private JsonNode send(String method, String path, String token, Map<String, Object> body, int expectedStatus)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s %s: %s", method, path, response.body()).isEqualTo(expectedStatus);
        return response.body().isEmpty() ? null : json.readTree(response.body());
    }
}

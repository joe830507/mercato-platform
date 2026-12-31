package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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

/** The products under {@code /api/v1/admin/catalog/products}. */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.opentelemetry.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + TestTokens.BUYER_ISSUER,
                "mercato.security.staff.issuer-uri=" + TestTokens.STAFF_ISSUER,
                "mercato.security.authorization-source=database"
        }
)
@Import(TestTokens.Decoders.class)
class AdminProductIntegrationTest {

    private static final String PRODUCTS = "/api/v1/admin/catalog/products";
    private static final String CATEGORIES = "/api/v1/admin/catalog/categories";
    private static final String REASON = "供應商通知停產";
    private static final String IMAGE = "https://images.example.com/main.jpg";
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
    private ObjectMapper objectMapper;

    @Autowired
    private MeterRegistry meters;

    private String admin;

    @BeforeEach
    void setUp() {
        admin = account("STAFF", "OPS_ADMIN");
    }

    @Test
    void createReadAndUpdateAreAudited() throws Exception {
        String category = category(null);
        String code = code();
        Map<String, Object> request = body("title", "  無線耳機 ", "categoryId", category, "description", "第一行\n第二行",
                "images", List.of(body("url", IMAGE, "primary", true)), "skus", List.of(sku(code, "黑"),
                        sku(code + "-W", "白")));

        JsonNode created = ok(post(PRODUCTS, request), 201);

        String id = created.get("productId").asString();
        assertThat(id).matches("prd_[0-9a-f]{32}");
        assertThat(created.propertyNames()).containsExactlyInAnyOrder("productId", "sellerId", "categoryId", "title",
                "description", "brand", "status", "version", "listedAt", "createdAt", "updatedAt", "images", "skus");
        assertThat(created.get("sellerId").asString()).isEqualTo("sel_self_operated");
        assertThat(created.get("title").asString()).isEqualTo("無線耳機");
        assertThat(created.get("status").asString()).isEqualTo("DRAFT");
        assertThat(created.get("listedAt").isNull()).isTrue();
        assertThat(created.get("brand").isNull()).isTrue();
        assertThat(created.get("skus")).hasSize(2);
        JsonNode sku = created.get("skus").get(0);
        assertThat(sku.propertyNames()).containsExactlyInAnyOrder("skuId", "skuCode", "specName", "attributes",
                "imageUrl", "status", "priceMinor", "currency", "priceVersion", "createdAt", "updatedAt");
        assertThat(sku.get("skuId").asString()).matches("sku_[0-9a-f]{32}");
        assertThat(sku.get("skuCode").asString()).isEqualTo(code);
        assertThat(ok(get(PRODUCTS + "/" + id), 200)).isEqualTo(created);

        Map<String, Object> update = update(created, "brand", "Nova", "description", "新的描述");
        JsonNode updated = ok(put(id, update), 200);
        assertThat(updated.get("version").asLong()).isEqualTo(2);
        assertThat(updated.get("brand").asString()).isEqualTo("Nova");
        // The same content again changes and records nothing.
        update.put("expectedVersion", 2);
        assertThat(ok(put(id, update), 200).get("version").asLong()).isEqualTo(2);

        assertThat(audit(id)).containsExactly("PRODUCT_CREATE:SUCCESS:", "PRODUCT_UPDATE:SUCCESS:");
        assertThat(column(id, "PRODUCT_CREATE", "before_state")).isNull();
        assertThat(column(id, "PRODUCT_CREATE", "after_state")).isEqualTo(tree(body("status", "DRAFT", "version", 1,
                "sellerId", "sel_self_operated", "categoryId", category, "title", "無線耳機", "brand", null,
                "imageCount", 1, "skuCount", 2)));
        assertThat(column(id, "PRODUCT_UPDATE", "before_state").get("version").asLong()).isEqualTo(1);
        assertThat(column(id, "PRODUCT_UPDATE", "after_state").get("brand").asString()).isEqualTo("Nova");
        JsonNode metadata = column(id, "PRODUCT_UPDATE", "metadata");
        assertThat(metadata.get("descriptionChanged").asBoolean()).isTrue();
        assertThat(metadata.get("imagesChanged").asBoolean()).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mercato_iam.audit_logs WHERE resource_type = 'sku'",
                Integer.class)).isZero();
    }

    @Test
    void statusChangesAreAuditedAndCountedAfterTheyCommit() throws Exception {
        String id = create(category(null), code()).get("productId").asString();
        double published = count("publish");
        double unpublished = count("unpublish");
        double archived = count("archive");

        assertProblem(status(id, "publish", body("expectedVersion", 9)), 409, "VERSION_CONFLICT");
        JsonNode active = ok(status(id, "publish", body("expectedVersion", 1)), 200);
        assertThat(active.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(active.get("listedAt").isNull()).isFalse();
        ok(status(id, "publish", body("expectedVersion", 2)), 200);
        assertThat(count("publish")).isEqualTo(published + 1);

        ok(status(id, "unpublish", body("expectedVersion", 2, "reason", REASON)), 200);
        ok(status(id, "archive", body("expectedVersion", 3, "reason", REASON)), 200);
        assertProblem(status(id, "archive", body("expectedVersion", 4, "reason", REASON)),
                409, "INVALID_STATUS_TRANSITION");

        assertThat(count("unpublish")).isEqualTo(unpublished + 1);
        assertThat(count("archive")).isEqualTo(archived + 1);
        assertThat(audit(id)).containsExactly("PRODUCT_CREATE:SUCCESS:", "PRODUCT_PUBLISH:DENIED:VERSION_CONFLICT",
                "PRODUCT_PUBLISH:SUCCESS:", "PRODUCT_UNPUBLISH:SUCCESS:", "PRODUCT_ARCHIVE:SUCCESS:",
                "PRODUCT_ARCHIVE:DENIED:INVALID_STATUS_TRANSITION");
        assertThat(column(id, "PRODUCT_UNPUBLISH", "before_state").get("status").asString()).isEqualTo("ACTIVE");
        assertThat(column(id, "PRODUCT_UNPUBLISH", "after_state").get("status").asString()).isEqualTo("INACTIVE");
    }

    @Test
    void refusalsAreAuditedAndInvalidRequestsAreNot() throws Exception {
        String category = category(null);
        String code = code();
        JsonNode draft = create(category, code);
        String id = draft.get("productId").asString();
        String parent = category(null);
        category(parent);
        String bare = ok(post(PRODUCTS, body("title", "空白草稿", "categoryId", category)), 201)
                .get("productId").asString();
        int unknownBefore = audit("unknown").size();

        assertProblem(post(PRODUCTS, body("title", "重複", "categoryId", category, "skus", List.of(sku(code, "黑")))),
                409, "SKU_CODE_EXISTS");
        assertProblem(post(PRODUCTS, body("title", "非葉", "categoryId", parent)), 409, "CATEGORY_NOT_LEAF");
        assertProblem(status(bare, "publish", body("expectedVersion", 1)), 409, "NO_ACTIVE_SKU");
        assertProblem(status("prd_missing", "publish", body("expectedVersion", 1)), 404, "NOT_FOUND");
        assertProblem(status("%E5%95%86", "publish", body("expectedVersion", 1)), 404, "NOT_FOUND");
        assertProblem(get(PRODUCTS + "/prd_missing"), 404, "NOT_FOUND");
        Map<String, Object> missing = update(draft);
        assertProblem(put("prd_missing", missing), 404, "NOT_FOUND");
        assertThat(audit("unknown").stream().skip(unknownBefore)).containsExactly("PRODUCT_CREATE:DENIED:SKU_CODE_EXISTS",
                "PRODUCT_CREATE:DENIED:CATEGORY_NOT_LEAF", "PRODUCT_PUBLISH:DENIED:NOT_FOUND");
        assertThat(audit("prd_missing"))
                .containsExactly("PRODUCT_PUBLISH:DENIED:NOT_FOUND", "PRODUCT_UPDATE:DENIED:NOT_FOUND");

        int before = auditRows();
        for (String field : List.of("title", "description", "categoryId", "brand", "images", "expectedVersion")) {
            Map<String, Object> partial = update(draft);
            partial.remove(field);
            assertProblem(put(id, partial), 400, "INVALID_REQUEST");
        }
        assertProblem(put(id, update(draft, "images", null)), 400, "INVALID_REQUEST");
        assertProblem(put(id, update(draft, "categoryId", "cat_missing")), 400, "INVALID_REQUEST");
        assertProblem(put(id, update(draft, "reason", "第一行\n第二行原因")), 400, "INVALID_REQUEST");
        assertProblem(status(id, "publish", body()), 400, "INVALID_REQUEST");
        assertProblem(status(id, "unpublish", body("expectedVersion", 1)), 400, "INVALID_REQUEST");
        assertProblem(status(id, "archive", body("expectedVersion", 1, "reason", "停產\t不再販售")),
                400, "INVALID_REQUEST");
        List<Object> nullElement = new ArrayList<>();
        nullElement.add(null);
        for (Object skus : List.of(nullElement, List.of(body("skuCode", code())),
                List.of(body("skuCode", code(), "priceMinor", 100.5, "currency", "TWD")),
                List.of(body("skuCode", code(), "priceMinor", 100)))) {
            assertProblem(post(PRODUCTS, body("title", "錯誤", "categoryId", category, "skus", skus)),
                    400, "INVALID_REQUEST");
        }
        assertProblem(post(PRODUCTS, body("title", "錯誤", "categoryId", category, "images",
                List.of(body("url", IMAGE)))), 400, "INVALID_REQUEST");
        assertProblem(post(PRODUCTS, body("categoryId", category)), 400, "INVALID_REQUEST");
        assertThat(auditRows()).isEqualTo(before);
    }

    @Test
    void theListFiltersAndPages() throws Exception {
        String root = category(null);
        String leaf = category(root);
        String code = code();
        String first = create(leaf, code).get("productId").asString();
        String second = create(leaf, code()).get("productId").asString();
        String third = ok(post(PRODUCTS, body("title", "空白草稿", "categoryId", leaf)), 201)
                .get("productId").asString();
        ok(status(second, "publish", body("expectedVersion", 1)), 200);

        JsonNode page = ok(get(PRODUCTS + "?categoryId=" + root + "&size=2&status="), 200);
        assertThat(ids(page)).containsExactly(third, second);
        assertThat(page.get("hasMore").asBoolean()).isTrue();
        String cursor = page.get("nextCursor").asString();
        JsonNode rest = ok(get(PRODUCTS + "?categoryId=" + root + "&size=2&cursor=" + cursor), 200);
        assertThat(ids(rest)).containsExactly(first);
        assertThat(rest.get("hasMore").asBoolean()).isFalse();
        assertThat(rest.get("nextCursor").isNull()).isTrue();

        JsonNode empty = page.get("items").get(0);
        assertThat(empty.propertyNames()).containsExactlyInAnyOrder("productId", "title", "status", "categoryId",
                "brand", "primaryImageUrl", "skuCount", "minPriceMinor", "maxPriceMinor", "currency", "version",
                "createdAt");
        assertThat(empty.get("skuCount").asInt()).isZero();
        assertThat(empty.get("minPriceMinor").isNull()).isTrue();
        assertThat(empty.get("currency").isNull()).isTrue();
        JsonNode listed = page.get("items").get(1);
        assertThat(listed.get("primaryImageUrl").asString()).isEqualTo(IMAGE);
        assertThat(listed.get("minPriceMinor").asLong()).isEqualTo(129000);
        assertThat(listed.get("currency").asString()).isEqualTo("TWD");

        assertThat(ids(ok(get(PRODUCTS + "?skuCode=" + code.toLowerCase()), 200))).containsExactly(first);
        assertThat(ids(ok(get(PRODUCTS + "?categoryId=" + root + "&status=ACTIVE"), 200))).containsExactly(second);
        assertThat(ids(ok(get(PRODUCTS + "?categoryId=no%20such%20id"), 200))).isEmpty();

        String tampered = Base64.getUrlEncoder().withoutPadding().encodeToString(
                new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)
                        .replace(second, first).getBytes(StandardCharsets.UTF_8));
        for (String query : List.of("cursor=" + cursor, "categoryId=" + root + "&cursor=" + tampered, "cursor=abc",
                "size=0", "size=101", "status=GONE", "skuCode=a%20b", "categoryId=a%00")) {
            assertProblem(get(PRODUCTS + "?" + query), 400, "INVALID_REQUEST");
        }
    }

    @Test
    void eachEndpointNeedsItsPermission() throws Exception {
        String category = category(null);
        JsonNode draft = create(category, code());
        String id = draft.get("productId").asString();
        String powerless = account("STAFF");
        String buyer = TestTokens.buyer(account("BUYER", "BUYER"), "BUYER");
        String token = TestTokens.staff(powerless);
        String product = PRODUCTS + "/" + id;

        List<HttpResponse<String>> refused = List.of(
                send("GET", token, PRODUCTS, null),
                send("GET", token, product, null),
                send("POST", token, PRODUCTS, body("title", "x", "categoryId", category)),
                send("PUT", token, product, update(draft)),
                send("POST", token, product + "/publish", body("expectedVersion", 1)),
                send("POST", token, product + "/unpublish", body("expectedVersion", 1, "reason", REASON)),
                send("POST", token, product + "/archive", body("expectedVersion", 1, "reason", REASON)));
        for (HttpResponse<String> response : refused) {
            assertProblem(response, 403, "FORBIDDEN");
        }
        assertProblem(send("GET", buyer, PRODUCTS, null), 403, "FORBIDDEN");
        assertProblem(send("GET", null, PRODUCTS, null), 401, "UNAUTHENTICATED");

        assertThat(jdbc.queryForList("""
                SELECT action FROM mercato_iam.audit_logs WHERE actor_id = ? AND outcome = 'DENIED'
                """, String.class, powerless)).containsOnly("HTTP_ACCESS_DENIED").hasSize(7);
        assertThat(audit(id)).containsExactly("PRODUCT_CREATE:SUCCESS:");
    }

    private String account(String realm, String... roles) {
        String accountId = UUID.randomUUID().toString();
        new AccountRows(jdbc).create(accountId, realm, "ACTIVE", roles);
        return accountId;
    }

    private static String code() {
        return "SKU-" + UUID.randomUUID();
    }

    private static Map<String, Object> body(Object... pairs) {
        Map<String, Object> body = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            body.put((String) pairs[i], pairs[i + 1]);
        }
        return body;
    }

    private static Map<String, Object> sku(String code, String color) {
        return body("skuCode", code, "attributes", List.of(body("name", "顏色", "value", color)),
                "priceMinor", 129000, "currency", "TWD");
    }

    /** An update that changes nothing but what the pairs say. */
    private static Map<String, Object> update(JsonNode product, Object... pairs) {
        Map<String, Object> update = body("title", product.get("title").asString(),
                "description", product.get("description").asString(),
                "categoryId", product.get("categoryId").asString(),
                "brand", null, "images", product.get("images"),
                "expectedVersion", product.get("version").asLong());
        update.putAll(body(pairs));
        return update;
    }

    private String category(String parentId) throws Exception {
        return ok(post(CATEGORIES, body("name", "分類 " + UUID.randomUUID(), "parentId", parentId)), 201)
                .get("categoryId").asString();
    }

    /** A draft that can be listed: one image and one active SKU. */
    private JsonNode create(String categoryId, String code) throws Exception {
        return ok(post(PRODUCTS, body("title", "商品", "categoryId", categoryId,
                "images", List.of(body("url", IMAGE, "primary", true)), "skus", List.of(sku(code, "黑")))), 201);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return send("GET", TestTokens.staff(admin), path, null);
    }

    private HttpResponse<String> post(String path, Map<String, Object> body) throws Exception {
        return send("POST", TestTokens.staff(admin), path, body);
    }

    private HttpResponse<String> put(String id, Map<String, Object> body) throws Exception {
        return send("PUT", TestTokens.staff(admin), PRODUCTS + "/" + id, body);
    }

    private HttpResponse<String> status(String id, String action, Map<String, Object> body) throws Exception {
        return post(PRODUCTS + "/" + id + "/" + action, body);
    }

    private HttpResponse<String> send(String method, String token, String path, Map<String, Object> body)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode ok(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return objectMapper.readTree(response.body());
    }

    private void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(objectMapper.readTree(response.body()).get("code").asString()).isEqualTo(code);
    }

    private static List<String> ids(JsonNode page) {
        List<String> ids = new ArrayList<>();
        page.get("items").forEach(item -> ids.add(item.get("productId").asString()));
        return ids;
    }

    private double count(String action) {
        return meters.get("mercato_catalog_status_changes_total").tag("action", action).counter().count();
    }

    /** {@code action:outcome:code} of every audit row about one product, oldest first. */
    private List<String> audit(String resourceId) {
        return jdbc.queryForList("""
                SELECT action || ':' || outcome || ':' || coalesce(metadata ->> 'code', '')
                FROM mercato_iam.audit_logs WHERE resource_type = 'product' AND resource_id = ?
                ORDER BY created_at, audit_id
                """, String.class, resourceId);
    }

    private JsonNode column(String resourceId, String action, String column) {
        String value = jdbc.queryForObject("SELECT " + column + "::text FROM mercato_iam.audit_logs"
                + " WHERE resource_id = ? AND action = ? AND outcome = 'SUCCESS'", String.class, resourceId, action);
        return value == null ? null : objectMapper.readTree(value);
    }

    private JsonNode tree(Object value) {
        return objectMapper.readTree(objectMapper.writeValueAsString(value));
    }

    private int auditRows() {
        return jdbc.queryForObject("SELECT count(*) FROM mercato_iam.audit_logs", Integer.class);
    }
}

package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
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

/** The SKUs under {@code /api/v1/admin/catalog/products/{productId}/skus}. */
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
class AdminSkuIntegrationTest {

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
    void everyCommandIsAuditedWithTheSkuAndItsProduct() throws Exception {
        String code = code();
        String product = create(category(null), code).get("productId").asString();
        String added = code + "-W";

        JsonNode created = ok(post(skus(product), with(sku(added, "白"), "expectedVersion", 1)), 201);
        assertThat(created.get("version").asLong()).isEqualTo(2);
        String id = created.get("skus").get(1).get("skuId").asString();
        assertThat(created.get("skus").get(1).get("skuCode").asString()).isEqualTo(added);
        String path = skus(product) + "/" + id;

        Map<String, Object> update = body("skuCode", added, "attributes", attributes("米白"), "imageUrl", IMAGE,
                "expectedVersion", 2);
        assertThat(ok(put(path, update), 200).get("version").asLong()).isEqualTo(3);
        // The same content, price and status again change and record nothing.
        update.put("expectedVersion", 3);
        assertThat(ok(put(path, update), 200).get("version").asLong()).isEqualTo(3);
        ok(post(path + "/price", price(129000, 3)), 200);
        ok(post(path + "/activate", body("expectedVersion", 3)), 200);
        ok(post(path + "/price", price(99000, 3)), 200);
        ok(post(path + "/deactivate", body("expectedVersion", 4, "reason", REASON)), 200);
        ok(post(path + "/activate", body("expectedVersion", 5)), 200);
        assertProblem(post(path + "/activate", body("expectedVersion", 5)), 409, "VERSION_CONFLICT");

        assertThat(audit(id)).containsExactly("SKU_CREATE:SUCCESS:", "SKU_UPDATE:SUCCESS:",
                "SKU_PRICE_CHANGE:SUCCESS:", "SKU_DEACTIVATE:SUCCESS:", "SKU_ACTIVATE:SUCCESS:",
                "SKU_ACTIVATE:DENIED:VERSION_CONFLICT");
        assertThat(jdbc.queryForList("""
                SELECT metadata ->> 'productId' FROM mercato_iam.audit_logs WHERE resource_id = ?
                """, String.class, id)).hasSize(6).containsOnly(product);
        assertThat(column(id, "SKU_CREATE", "before_state")).isNull();
        assertThat(column(id, "SKU_PRICE_CHANGE", "before_state")).isEqualTo(tree(body("status", "ACTIVE",
                "version", 3, "skuCode", added, "specName", "米白", "priceMinor", 129000, "currency", "TWD",
                "priceVersion", 1, "imageUrl", IMAGE)));
        assertThat(column(id, "SKU_PRICE_CHANGE", "after_state")).isEqualTo(tree(body("status", "ACTIVE",
                "version", 4, "skuCode", added, "specName", "米白", "priceMinor", 99000, "currency", "TWD",
                "priceVersion", 2, "imageUrl", IMAGE)));
        assertThat(column(id, "SKU_DEACTIVATE", "after_state").get("status").asString()).isEqualTo("INACTIVE");
    }

    @Test
    void theAuditAndTheOutboxEventCarryTheTraceOfTheRequest() throws Exception {
        JsonNode draft = create(category(null), code());
        String product = draft.get("productId").asString();
        String id = draft.get("skus").get(0).get("skuId").asString();

        long version = 1;
        for (String flags : List.of("01", "00")) {
            String traceId = UUID.randomUUID().toString().replace("-", "");
            String path = skus(product) + "/" + id + "/price";
            HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + TestTokens.staff(admin))
                    .header("traceparent", "00-" + traceId + "-00f067aa0ba902b7-" + flags)
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(price(129000 + version * 100, version))))
                    .build();
            version = ok(HTTP.send(request, HttpResponse.BodyHandlers.ofString()), 200).get("version").asLong();

            assertThat(jdbc.queryForList("SELECT trace_id FROM mercato_iam.audit_logs"
                    + " WHERE resource_id = ? AND action = 'SKU_PRICE_CHANGE'", String.class, id)).contains(traceId);
            Map<String, Object> event = jdbc.queryForMap("""
                    SELECT traceparent, payload ->> 'traceparent' AS in_payload
                    FROM mercato_outbox.outbox_events WHERE aggregate_id = ? ORDER BY sequence_id DESC LIMIT 1
                    """, product);
            assertThat((String) event.get("traceparent"))
                    .matches("00-" + traceId + "-[0-9a-f]{16}-" + flags)
                    .isEqualTo(event.get("in_payload"));
        }
    }

    @Test
    void aSkuOfAnotherProductIsNotFoundAndNothingChanges() throws Exception {
        String category = category(null);
        JsonNode mine = create(category, code());
        JsonNode other = create(category, code());
        String product = mine.get("productId").asString();
        String otherProduct = other.get("productId").asString();
        String foreign = other.get("skus").get(0).get("skuId").asString();
        String path = skus(product) + "/" + foreign;
        double changes = priceChanges("down") + priceChanges("up");
        double deactivated = deactivations();

        assertProblem(put(path, body("skuCode", code(), "attributes", attributes("紅"), "imageUrl", null,
                "expectedVersion", 1)), 404, "NOT_FOUND");
        assertProblem(post(path + "/price", price(100, 1)), 404, "NOT_FOUND");
        assertProblem(post(path + "/activate", body("expectedVersion", 1)), 404, "NOT_FOUND");
        assertProblem(post(path + "/deactivate", body("expectedVersion", 1)), 404, "NOT_FOUND");
        String own = mine.get("skus").get(0).get("skuId").asString();
        assertProblem(post(skus("prd_missing") + "/" + own + "/price", price(100, 1)), 404, "NOT_FOUND");
        assertProblem(post(skus("prd_missing"), with(sku(code(), "紅"), "expectedVersion", 1)), 404, "NOT_FOUND");
        // Wrong content is refused first.
        assertProblem(post(path + "/price", price(150, 1)), 400, "INVALID_REQUEST");

        assertThat(ok(get(PRODUCTS + "/" + otherProduct), 200)).isEqualTo(other);
        assertThat(ok(get(PRODUCTS + "/" + product), 200)).isEqualTo(mine);
        assertThat(priceChanges("down") + priceChanges("up")).isEqualTo(changes);
        assertThat(deactivations()).isEqualTo(deactivated);
        assertThat(audit(foreign)).containsExactly("SKU_UPDATE:DENIED:NOT_FOUND", "SKU_PRICE_CHANGE:DENIED:NOT_FOUND",
                "SKU_ACTIVATE:DENIED:NOT_FOUND", "SKU_DEACTIVATE:DENIED:NOT_FOUND");
        assertThat(jdbc.queryForList("""
                SELECT metadata ->> 'productId' FROM mercato_iam.audit_logs WHERE resource_id = ?
                """, String.class, foreign)).containsOnly(product);
    }

    @Test
    void priceAndStatusChangesAreCountedOnceTheyCommit() throws Exception {
        String code = code();
        JsonNode draft = create(category(null), code);
        String product = draft.get("productId").asString();
        String path = skus(product) + "/" + draft.get("skus").get(0).get("skuId").asString();
        double up = priceChanges("up");
        double down = priceChanges("down");
        double deactivated = deactivations();
        DistributionSummary ratios = meters.get("mercato_catalog_price_drop_ratio").summary();
        long drops = ratios.count();
        double total = ratios.totalAmount();

        assertProblem(post(path + "/price", price(100, 9)), 409, "VERSION_CONFLICT");
        ok(post(path + "/price", price(129000, 1)), 200);
        ok(post(path + "/price", price(258000, 1)), 200);
        ok(post(path + "/price", price(25800, 2)), 200);
        ok(post(path + "/deactivate", body("expectedVersion", 3)), 200);
        ok(post(path + "/deactivate", body("expectedVersion", 4)), 200);

        assertThat(priceChanges("up")).isEqualTo(up + 1);
        assertThat(priceChanges("down")).isEqualTo(down + 1);
        assertThat(ratios.count()).isEqualTo(drops + 1);
        assertThat(ratios.totalAmount()).isEqualTo(total + 0.9);
        // A drop of exactly 90% falls above the bucket of the threshold.
        assertThat(Arrays.stream(ratios.takeSnapshot().histogramCounts())
                .filter(bucket -> bucket.bucket() == 0.899999)
                .findFirst().orElseThrow().count()).isZero();
        assertThat(deactivations()).isEqualTo(deactivated + 1);
    }

    @Test
    void theLastActiveSkuOfAListedProductStays() throws Exception {
        JsonNode draft = create(category(null), code());
        String product = draft.get("productId").asString();
        String id = draft.get("skus").get(0).get("skuId").asString();
        ok(post(PRODUCTS + "/" + product + "/publish", body("expectedVersion", 1)), 200);
        double deactivated = deactivations();

        assertProblem(post(skus(product) + "/" + id + "/deactivate", body("expectedVersion", 2)),
                409, "LAST_ACTIVE_SKU");

        assertThat(deactivations()).isEqualTo(deactivated);
        assertThat(audit(id)).containsExactly("SKU_DEACTIVATE:DENIED:LAST_ACTIVE_SKU");
    }

    @Test
    void skuConflictsNameTheFieldAtFault() throws Exception {
        String category = category(null);
        String taken = code();
        JsonNode draft = create(category, taken);
        String product = draft.get("productId").asString();
        String first = code();

        assertConflict(products(category, sku(first, "黑"), sku(taken, "白")),
                "SKU_CODE_EXISTS", "skus[1].skuCode");
        assertConflict(products(category, sku(first, "黑"), sku(first.toLowerCase(), "白")),
                "SKU_CODE_EXISTS", "skus[1].skuCode");
        assertConflict(products(category, sku(first, "黑"), sku(code(), "黑")),
                "SKU_SPEC_DUPLICATE", "skus[1].attributes");
        assertConflict(products(category, sku(first, "黑"), with(sku(code(), "白"), "attributes", List.of())),
                "SKU_SPEC_NAMES_MISMATCH", "skus[1].attributes");

        assertConflict(post(skus(product), with(sku(taken, "白"), "expectedVersion", 1)),
                "SKU_CODE_EXISTS", "skuCode");
        assertConflict(post(skus(product), with(sku(code(), "黑"), "expectedVersion", 1)),
                "SKU_SPEC_DUPLICATE", "attributes");
        assertConflict(post(skus(product), with(sku(code(), "白"), "attributes", List.of(), "expectedVersion", 1)),
                "SKU_SPEC_NAMES_MISMATCH", "attributes");
        String second = ok(post(skus(product), with(sku(code(), "白"), "expectedVersion", 1)), 201)
                .get("skus").get(1).get("skuId").asString();
        assertConflict(put(skus(product) + "/" + second, body("skuCode", taken, "attributes", attributes("白"),
                "imageUrl", null, "expectedVersion", 2)), "SKU_CODE_EXISTS", "skuCode");
        // A refused creation has no ID yet, but keeps its product.
        assertThat(jdbc.queryForList("""
                SELECT metadata ->> 'code' FROM mercato_iam.audit_logs
                WHERE action = 'SKU_CREATE' AND resource_id = 'unknown' AND metadata ->> 'productId' = ?
                ORDER BY created_at, audit_id
                """, String.class, product))
                .containsExactly("SKU_CODE_EXISTS", "SKU_SPEC_DUPLICATE", "SKU_SPEC_NAMES_MISMATCH");
    }

    @Test
    void invalidRequestsAreRefusedAndNotAudited() throws Exception {
        JsonNode draft = create(category(null), code());
        String product = draft.get("productId").asString();
        String path = skus(product) + "/" + draft.get("skus").get(0).get("skuId").asString();
        int before = auditRows();

        for (String field : List.of("skuCode", "attributes", "imageUrl", "expectedVersion")) {
            Map<String, Object> partial = body("skuCode", code(), "attributes", attributes("黑"), "imageUrl", null,
                    "expectedVersion", 1);
            partial.remove(field);
            assertProblem(put(path, partial), 400, "INVALID_REQUEST");
        }
        assertProblem(put(path, body("skuCode", code(), "attributes", null, "imageUrl", null,
                "expectedVersion", 1)), 400, "INVALID_REQUEST");
        assertProblem(post(skus(product), sku(code(), "白")), 400, "INVALID_REQUEST");
        assertProblem(post(path + "/price", body("priceMinor", 100, "expectedVersion", 1)), 400, "INVALID_REQUEST");
        assertProblem(post(path + "/price", body("priceMinor", 100.5, "currency", "TWD", "expectedVersion", 1)),
                400, "INVALID_REQUEST");
        assertProblem(post(path + "/activate", body()), 400, "INVALID_REQUEST");
        assertProblem(post(path + "/deactivate", body("expectedVersion", 1, "reason", "短")), 400, "INVALID_REQUEST");

        assertThat(auditRows()).isEqualTo(before);
    }

    @Test
    void writingAndPublishingAreSeparatePermissions() throws Exception {
        JsonNode draft = create(category(null), code());
        String product = draft.get("productId").asString();
        String id = draft.get("skus").get(0).get("skuId").asString();
        String path = skus(product) + "/" + id;
        String writer = staffWith("catalog:product:write");
        String publisher = staffWith("catalog:product:publish");

        List<HttpResponse<String>> refused = List.of(
                send("POST", TestTokens.staff(publisher), skus(product), with(sku(code(), "白"), "expectedVersion", 1)),
                send("PUT", TestTokens.staff(publisher), path, body("skuCode", code(), "attributes", attributes("黑"),
                        "imageUrl", null, "expectedVersion", 1)),
                send("POST", TestTokens.staff(publisher), path + "/price", price(100, 1)),
                send("POST", TestTokens.staff(writer), path + "/activate", body("expectedVersion", 1)),
                send("POST", TestTokens.staff(writer), path + "/deactivate", body("expectedVersion", 1)));
        for (HttpResponse<String> response : refused) {
            assertProblem(response, 403, "FORBIDDEN");
        }
        assertProblem(send("POST", null, path + "/price", price(100, 1)), 401, "UNAUTHENTICATED");
        assertThat(audit(id)).isEmpty();

        ok(send("POST", TestTokens.staff(writer), path + "/price", price(100, 1)), 200);
        ok(send("POST", TestTokens.staff(publisher), path + "/deactivate", body("expectedVersion", 2)), 200);
    }

    /** A staff account whose only role grants only this permission. */
    private String staffWith(String permission) {
        String roleCode = "TEST_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.update("""
                INSERT INTO mercato_iam.roles (role_id, role_code, realm_type, scope_type, display_name, is_system,
                    allows_reserved, version, created_at, updated_at)
                SELECT gen_random_uuid(), ?, realm_type, scope_type, ?, FALSE, FALSE, 1, now(), now()
                FROM mercato_iam.roles WHERE role_code = 'OPS_ADMIN'
                """, roleCode, roleCode);
        jdbc.update("""
                INSERT INTO mercato_iam.role_permissions
                    (role_id, permission_code, allows_reserved, is_reserved, created_at)
                SELECT role_id, ?, FALSE, FALSE, now() FROM mercato_iam.roles WHERE role_code = ?
                """, permission, roleCode);
        return account("STAFF", roleCode);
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

    private static String skus(String productId) {
        return PRODUCTS + "/" + productId + "/skus";
    }

    private static List<Map<String, Object>> attributes(String color) {
        return List.of(body("name", "顏色", "value", color));
    }

    private static Map<String, Object> with(Map<String, Object> body, Object... pairs) {
        body.putAll(body(pairs));
        return body;
    }

    private static Map<String, Object> price(long priceMinor, long expectedVersion) {
        return body("priceMinor", priceMinor, "currency", "TWD", "expectedVersion", expectedVersion);
    }

    private HttpResponse<String> put(String path, Map<String, Object> body) throws Exception {
        return send("PUT", TestTokens.staff(admin), path, body);
    }

    @SafeVarargs
    private HttpResponse<String> products(String categoryId, Map<String, Object>... skus) throws Exception {
        return post(PRODUCTS, body("title", "商品", "categoryId", categoryId, "skus", List.of(skus)));
    }

    private void assertConflict(HttpResponse<String> response, String code, String field) {
        assertProblem(response, 409, code);
        JsonNode errors = objectMapper.readTree(response.body()).get("details").get("errors");
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0).get("field").asString()).isEqualTo(field);
        assertThat(errors.get(0).get("code").asString()).isEqualTo("INVALID_VALUE");
        assertThat(errors.get(0).get("reason").asString()).isNotBlank();
    }

    private double priceChanges(String direction) {
        return meters.get("mercato_catalog_price_changes_total").tag("direction", direction).counter().count();
    }

    private double deactivations() {
        return meters.get("mercato_catalog_status_changes_total").tag("action", "sku_deactivate").counter().count();
    }

    /** {@code action:outcome:code} of every audit row about one SKU, oldest first. */
    private List<String> audit(String resourceId) {
        return jdbc.queryForList("""
                SELECT action || ':' || outcome || ':' || coalesce(metadata ->> 'code', '')
                FROM mercato_iam.audit_logs WHERE resource_type = 'sku' AND resource_id = ?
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

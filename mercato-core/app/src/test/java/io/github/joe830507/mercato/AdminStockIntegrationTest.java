package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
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

@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + TestTokens.BUYER_ISSUER,
                "mercato.security.staff.issuer-uri=" + TestTokens.STAFF_ISSUER,
                "mercato.security.authorization-source=database"
        }
)
@Import(TestTokens.Decoders.class)
class AdminStockIntegrationTest {

    private static final String ROOT = "/api/v1/admin/inventory/stocks";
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
    private InventoryModuleApi inventory;

    @Autowired
    private MeterRegistry meters;

    private String actor;
    private String token;
    private String sku;

    @BeforeEach
    void setup() throws Exception {
        actor = account("OPS_ADMIN");
        token = TestTokens.staff(actor);
        String category = call(token, "/api/v1/admin/catalog/categories", null,
                Map.of("name", id()), 201).get("categoryId").asString();
        sku = call(token, "/api/v1/admin/catalog/products", null,
                Map.of("categoryId", category, "title", "stock test", "skus", List.of(
                        Map.of("skuCode", id(), "attributes", List.of(Map.of("name", "color", "value", "red")),
                                "priceMinor", 100, "currency", "TWD"))), 201)
                .get("skus").get(0).get("skuId").asString();
    }

    @Test
    void distinctBatchLimitAndDenialAfterRollback() throws Exception {
        String ids = IntStream.range(0, 100).mapToObj(i -> "sku_" + i).collect(Collectors.joining(","));
        assertThat(get("?skuIds=" + ids + ",sku_0").get("items")).hasSize(100);
        call(token, ROOT + "?skuIds=" + ids + ",sku_100", null, null, 400);
        String key = id();
        adjust(key, -1, 409);
        assertThat(get("/" + sku).get("updatedAt").isNull()).isTrue();
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM mercato_iam.audit_logs WHERE outcome='DENIED' AND resource_id=?
                AND metadata->>'code'='INSUFFICIENT_STOCK' AND metadata->>'delta'='-1' AND metadata->>'adjustmentId'=?
                """, Integer.class, sku, key)).isOne();
        assertThat(audits(sku)).containsExactly("DENIED:INSUFFICIENT_STOCK");
    }

    @Test
    void readsDoNotBlockAndTimedOutWritesCanRetry() throws Exception {
        adjust(id(), 2, 200);
        String key = id();
        try (var connection = jdbc.getDataSource().getConnection();
             var lock = connection.prepareStatement("SELECT * FROM mercato_inventory.stock WHERE sku_id=? FOR UPDATE")) {
            connection.setAutoCommit(false);
            lock.setString(1, sku);
            lock.execute();
            assertThat(get("/" + sku).get("availableQty").asInt()).isEqualTo(2);
            assertThat(adjust(key, 1, 503).get("code").asString()).isEqualTo("SERVICE_UNAVAILABLE");
            connection.rollback();
        }
        assertThat(adjust(key, 1, 200).get("availableAfter").asInt()).isEqualTo(3);
    }

    @Test
    void inactiveAndArchivedAreAdjustableButSellerMismatchIsAnInternalError() throws Exception {
        jdbc.update("UPDATE mercato_catalog.sku SET status='INACTIVE' WHERE sku_id=?", sku);
        adjust(id(), 1, 200);
        for (String status : List.of("INACTIVE", "ARCHIVED")) {
            jdbc.update("""
                    UPDATE mercato_catalog.product SET status=?, listed_at=now()
                    WHERE product_id=(SELECT product_id FROM mercato_catalog.sku WHERE sku_id=?)
                    """, status, sku);
            adjust(id(), 1, 200);
        }
        jdbc.update("UPDATE mercato_inventory.stock SET seller_id='other' WHERE sku_id=?", sku);
        assertThat(adjust(id(), 1, 500).get("code").asString()).isEqualTo("INTERNAL_ERROR");
        assertThat(get("/" + sku).get("availableQty").asInt()).isEqualTo(3);
    }

    @Test
    void stockAndLedgerPaging() throws Exception {
        assertThat(get("/" + sku).get("updatedAt").isNull()).isTrue();
        assertThat(get("/" + sku + "/movements").get("items")).isEmpty();
        String first = adjust(id(), 7, 200).get("movementId").asString();
        adjust(id(), -2, 200);
        var items = get("?skuIds=unknown," + sku + ",unknown").get("items");
        assertThat(items).hasSize(2);
        assertThat(items.get(0).get("updatedAt").isNull()).isTrue();
        assertThat(items.get(1)).isEqualTo(get("/" + sku));
        assertThat(items.get(1).get("totalQty").asInt()).isEqualTo(5);
        String path = "/" + sku + "/movements?size=1";
        JsonNode page = get(path);
        assertThat(page.get("hasMore").asBoolean()).isTrue();
        var movement = page.get("items").get(0);
        assertThat(movement.get("movementId").isString()).isTrue();
        assertThat(movement.get("availableBefore").asInt()).isEqualTo(7);
        assertThat(movement.get("checkoutId").isNull()).isTrue();
        String cursor = page.get("nextCursor").asString();
        adjust(id(), 3, 200);
        var last = get(path + "&cursor=" + cursor);
        assertThat(last.get("items").get(0).get("movementId").asString()).isEqualTo(first);
        assertThat(last.get("hasMore").asBoolean()).isFalse();
        assertThat(last.get("nextCursor").isNull()).isTrue();
        for (String invalid : List.of("", "?skuIds=a,,b", "?skuIds=x!", path + "&cursor=" + cursor + "a",
                "/unknown/movements?cursor=" + cursor, "/bad!/movements?size=101", "/unknown/movements?size=0")) {
            call(token, ROOT + invalid, null, null, 400);
        }
        for (String absent : List.of("/bad!", "/unknown", "/unknown/movements")) {
            call(token, ROOT + absent, null, null, 404);
        }
        assertThat(audits(sku)).containsExactly("SUCCESS:", "SUCCESS:", "SUCCESS:");
    }

    @Test
    void originalMovementIsReplayedAndOnlyChangesAreAudited() throws Exception {
        String key = id();
        var first = adjust(key, 5, 200);
        assertThat(first.get("availableAfter").asInt()).isEqualTo(5);
        assertThat(first.get("actorId").asString()).isEqualTo(actor);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM mercato_iam.audit_logs WHERE resource_type='stock' AND resource_id=?
                AND action='STOCK_ADJUST' AND actor_id=? AND reason='counted' AND correlation_id='stock-test'
                AND before_state='{"availableQty":0,"reservedQty":0}'::jsonb
                AND after_state='{"availableQty":5,"reservedQty":0}'::jsonb
                AND metadata->>'adjustmentId'=? AND metadata->>'movementId'=? AND metadata->>'delta'='5'
                """, Integer.class, sku, actor, key, first.get("movementId").asString())).isOne();
        adjust(id(), 1, 200);
        assertThat(call(TestTokens.staff(account("SUPER_ADMIN")), adjustments(sku), key,
                Map.of("delta", 5, "reason", "\t counted\n"), 200)).isEqualTo(first);
        assertThat(adjust(key, -10, 409).get("code").asString()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        String unknown = id();
        call(token, adjustments(unknown), key, Map.of("delta", 5, "reason", "counted"), 404);
        assertThat(audits(unknown)).containsExactly("DENIED:NOT_FOUND");
        String retry = id();
        assertThat(adjust(retry, -7, 409).get("details").get("availableQty").asInt()).isEqualTo(6);
        adjust(id(), 1, 200);
        adjust(retry, -7, 200);
        assertThat(audits(sku)).containsExactlyInAnyOrder("SUCCESS:", "SUCCESS:", "SUCCESS:", "SUCCESS:",
                "DENIED:IDEMPOTENCY_KEY_CONFLICT", "DENIED:INSUFFICIENT_STOCK");
    }

    @Test
    void deniedAuditFailureCountsOnceAndPreservesTheStockRefusal() throws Exception {
        adjust(id(), 2, 200);
        JsonNode stock = get("/" + sku);
        JsonNode movements = get("/" + sku + "/movements");
        var failures = meters.get("mercato_audit_write_failed_total").counter();
        double baseline = failures.count();
        jdbc.execute("""
                ALTER TABLE mercato_iam.audit_logs ADD CONSTRAINT fail_stock_denied
                CHECK (action <> 'STOCK_ADJUST' OR outcome <> 'DENIED') NOT VALID
                """);
        try {
            JsonNode refusal = adjust(id(), -3, 409);
            assertThat(refusal.get("code").asString()).isEqualTo("INSUFFICIENT_STOCK");
            assertThat(refusal.get("details").get("availableQty").asInt()).isEqualTo(2);
        } finally {
            jdbc.execute("ALTER TABLE mercato_iam.audit_logs DROP CONSTRAINT fail_stock_denied");
        }
        assertThat(failures.count()).isEqualTo(baseline + 1);
        assertThat(get("/" + sku)).isEqualTo(stock);
        assertThat(get("/" + sku + "/movements")).isEqualTo(movements);
        assertThat(audits(sku)).containsExactly("SUCCESS:");
    }

    @Test
    void auditInsertFailureRollsBackStockAndMovement() throws Exception {
        jdbc.execute("""
                ALTER TABLE mercato_iam.audit_logs ADD CONSTRAINT fail_stock_success
                CHECK (action <> 'STOCK_ADJUST' OR outcome <> 'SUCCESS') NOT VALID
                """);
        String key = id();
        try {
            adjust(key, 4, 503);
        } finally {
            jdbc.execute("ALTER TABLE mercato_iam.audit_logs DROP CONSTRAINT fail_stock_success");
        }
        assertThat(get("/" + sku).get("updatedAt").isNull()).isTrue();
        assertThat(get("/" + sku + "/movements").get("items")).isEmpty();
        assertThat(audits(sku)).isEmpty();
        adjust(key, 4, 200);
        assertThat(audits(sku)).containsExactly("SUCCESS:");
    }

    @Test
    void validationPrecedesLookupAndDoesNotAudit() throws Exception {
        for (Object delta : List.of(0, -100001, 100001, 1.5, "5", 2147483648L, Integer.MIN_VALUE)) {
            var errors = adjust(id(), delta, 400).get("details").get("errors");
            assertThat(errors.get(0).get("field").asString()).isEqualTo("delta");
        }
        for (String reason : List.of("", "    ", "😀".repeat(4), "😀".repeat(501), "hello\0", "abc\tdef")) {
            call(token, adjustments(sku), id(), Map.of("delta", 1, "reason", reason), 400);
        }
        adjust(null, 1, 400);
        adjust("x".repeat(65), 1, 400);
        call(token, adjustments("bad!"), id(), Map.of("delta", 0), 400);
        assertThat(audits(sku)).isEmpty();
        for (int n : List.of(5, 500)) {
            String text = "😀".repeat(n);
            var result = call(token, adjustments(sku), id(), Map.of("delta", 100000, "reason", text), 200);
            assertThat(result.get("reason").asString()).isEqualTo(text);
        }
        adjust(id(), -100000, 200);
    }

    @Test
    void platformPermissionsAreIndependentAndCheckedBeforeInput() throws Exception {
        String disabled = id();
        new AccountRows(jdbc).create(disabled, "STAFF", "DISABLED", "OPS_ADMIN");
        String buyer = id();
        new AccountRows(jdbc).create(buyer, "BUYER", "ACTIVE", "BUYER");
        String reader = staffWith("READ_ONLY", "inventory:stock:read");
        String writer = staffWith("ADJUST_ONLY", "inventory:stock:adjust");
        for (String path : List.of(ROOT + "?skuIds=" + sku, ROOT + "/" + sku, ROOT + "/" + sku + "/movements",
                adjustments(sku))) {
            boolean write = path.endsWith("/adjustments");
            Object body = write ? Map.of("delta", 0, "reason", "counted") : null;
            assertThat(call(null, path, id(), body, 401).get("code").asString()).isEqualTo("UNAUTHENTICATED");
            assertThat(call(TestTokens.buyer(buyer), path, id(), body, 403).get("code").asString())
                    .isEqualTo("FORBIDDEN");
            assertThat(call(TestTokens.staff(disabled), path, id(), body, 403).get("code").asString())
                    .isEqualTo("ACCOUNT_NOT_ACTIVE");
            call(write ? reader : writer, path, id(), body, 403);
            call(write ? writer : reader, path, id(), write ? Map.of("delta", 1, "reason", "counted") : null, 200);
        }
        call(writer, ROOT + "?skuIds=bad!", null, null, 403);
        assertThat(audits(sku)).containsExactly("SUCCESS:");
    }

    private String staffWith(String role, String permission) {
        jdbc.update("""
                INSERT INTO mercato_iam.roles (role_id, role_code, realm_type, scope_type, display_name, is_system,
                    allows_reserved, version, created_at, updated_at)
                VALUES (gen_random_uuid(), ?, 'STAFF', 'PLATFORM', 'Inventory', false, false, 1, now(), now())
                """, role);
        jdbc.update("""
                INSERT INTO mercato_iam.role_permissions (role_id, permission_code, allows_reserved, is_reserved, created_at)
                SELECT role_id, ?, false, false, now() FROM mercato_iam.roles WHERE role_code=?
                """, permission, role);
        return TestTokens.staff(account(role));
    }

    @Test
    void limitIncludesReservationsAndRejectedKeyRemainsFree() throws Exception {
        String seller = jdbc.queryForObject("SELECT seller_id FROM mercato_catalog.sku WHERE sku_id=?", String.class, sku);
        jdbc.update("""
                WITH seed AS (
                    INSERT INTO mercato_inventory.stock (sku_id, seller_id, available_qty, reserved_qty, created_at, updated_at)
                    VALUES (?, ?, 9999998, 0, now(), now())
                    RETURNING *
                )
                INSERT INTO mercato_inventory.stock_movement (sku_id, seller_id, movement_type, adjustment_id,
                    available_delta, reserved_delta, available_before, available_after, reserved_before, reserved_after,
                    actor_id, reason, occurred_at)
                SELECT sku_id, seller_id, 'ADJUST', ?, available_qty, 0, 0, available_qty, 0, 0, 'test', 'initial', now()
                FROM seed
                """, sku, seller, id());
        inventory.reserve(id(), Instant.now().plusSeconds(900), List.of(new ReservationLine(sku, 2)));
        assertThat(adjust(id(), 1, 200).get("reservedQty").asInt()).isEqualTo(2);
        adjust(id(), 1, 200);
        String key = id();
        var refusal = adjust(key, 1, 409);
        assertThat(refusal.get("code").asString()).isEqualTo("STOCK_LIMIT_EXCEEDED");
        assertThat(refusal.get("details").get("limit").asInt()).isEqualTo(10000000);
        assertThat(refusal.get("details").get("totalQty").asInt()).isEqualTo(10000000);
        adjust(id(), -1, 200);
        adjust(key, 1, 200);
    }

    private String account(String role) {
        String id = id();
        new AccountRows(jdbc).create(id, "STAFF", "ACTIVE", role);
        return id;
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    private static String adjustments(String id) {
        return ROOT + "/" + id + "/adjustments";
    }

    private List<String> audits(String id) {
        return jdbc.queryForList("""
                SELECT outcome || ':' || coalesce(metadata->>'code','') FROM mercato_iam.audit_logs
                WHERE resource_type='stock' AND resource_id=? AND action='STOCK_ADJUST'
                """, String.class, id);
    }

    private JsonNode get(String suffix) throws Exception {
        return call(token, ROOT + suffix, null, null, 200);
    }

    private JsonNode adjust(String key, Object delta, int status) throws Exception {
        return call(token, adjustments(sku), key,
                Map.of("delta", delta, "reason", "counted", "sellerId", "spoof", "availableQty", 100), status);
    }

    private JsonNode call(String bearer, String path, String key, Object body, int status) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .timeout(java.time.Duration.ofSeconds(15))
                .header("Content-Type", "application/json").header("X-Correlation-Id", "stock-test");
        if (bearer != null) {
            request.header("Authorization", "Bearer " + bearer);
        }
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        if (body != null) {
            request.POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
        }
        var response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        assertThat(response.headers().firstValue("X-Correlation-Id")).contains("stock-test");
        JsonNode json = objectMapper.readTree(response.body());
        if (status >= 400) {
            assertThat(response.headers().firstValue("Content-Type").orElseThrow()).contains("application/problem+json");
            assertThat(json.get("status").asInt()).isEqualTo(status);
            assertThat(json.get("correlationId").asString()).isEqualTo("stock-test");
            assertThat(json.get("details").isObject()).isTrue();
            if (status == 400) {
                assertThat(json.get("code").asString()).isEqualTo("INVALID_REQUEST");
            }
        }
        return json;
    }
}

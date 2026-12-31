package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.NewProduct;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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

/** Creating, renaming and deleting categories under {@code /api/v1/admin/catalog/categories}. */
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
class AdminCategoryIntegrationTest {

    private static final String PATH = "/api/v1/admin/catalog/categories";
    private static final String REASON = "依工單整理分類";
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
    private CatalogModuleApi catalog;

    private String admin;

    @BeforeEach
    void setUp() {
        admin = account("STAFF", "OPS_ADMIN");
    }

    @Test
    void createRenameAndDeleteAreAuditedAndPublished() throws Exception {
        String rootName = unique();
        HttpResponse<String> response = create(admin, body("name", "  " + rootName + " ", "reason", REASON));

        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        JsonNode created = json(response);
        assertThat(created.propertyNames()).containsExactlyInAnyOrder("categoryId", "parentId", "name", "version");
        String id = created.get("categoryId").asString();
        assertThat(id).matches("cat_[0-9a-f]{32}");
        assertThat(created.get("parentId").isNull()).isTrue();
        assertThat(created.get("name").asString()).isEqualTo(rootName);
        assertThat(created.get("version").asLong()).isEqualTo(1);

        String newName = unique();
        HttpResponse<String> renamed = rename(admin, id, body("name", newName, "expectedVersion", 1));
        assertThat(renamed.statusCode()).as(renamed.body()).isEqualTo(200);
        assertThat(json(renamed).get("version").asLong()).isEqualTo(2);

        HttpResponse<String> unchanged = rename(admin, id, body("name", newName, "expectedVersion", 2));
        assertThat(unchanged.statusCode()).isEqualTo(200);
        assertThat(json(unchanged).get("version").asLong()).isEqualTo(2);

        HttpResponse<String> deleted = delete(admin, id, "?expectedVersion=2");
        assertThat(deleted.statusCode()).as(deleted.body()).isEqualTo(204);
        assertThat(deleted.body()).isEmpty();

        assertThat(audit(id)).containsExactly(
                "CATEGORY_CREATE:SUCCESS:", "CATEGORY_UPDATE:SUCCESS:", "CATEGORY_DELETE:SUCCESS:");
        assertThat(state(id, "CATEGORY_CREATE", "before_state")).isNull();
        assertThat(state(id, "CATEGORY_CREATE", "after_state")).isEqualTo(categoryState(rootName, 1));
        assertThat(state(id, "CATEGORY_UPDATE", "before_state")).isEqualTo(categoryState(rootName, 1));
        assertThat(state(id, "CATEGORY_UPDATE", "after_state")).isEqualTo(categoryState(newName, 2));
        assertThat(state(id, "CATEGORY_DELETE", "before_state")).isEqualTo(categoryState(newName, 2));
        assertThat(state(id, "CATEGORY_DELETE", "after_state")).isNull();
        assertThat(jdbc.queryForMap("""
                SELECT actor_id, actor_role, resource_type, reason FROM mercato_iam.audit_logs
                WHERE resource_id = ? AND action = 'CATEGORY_CREATE'
                """, id)).containsEntry("actor_id", admin).containsEntry("actor_role", "OPS_ADMIN")
                .containsEntry("resource_type", "category").containsEntry("reason", REASON);
        assertThat(events(id)).isEqualTo(3);
    }

    @Test
    void refusalsAreAuditedAfterTheChangeIsRolledBack() throws Exception {
        String name = unique();
        String parent = createId(body("name", name));
        String child = createId(body("name", unique(), "parentId", parent));
        String full = createId(body("name", unique()));
        catalog.createProduct(new NewProduct(
                "prd_" + UUID.randomUUID(), "sel_self_operated", full, "商品", "", null, List.of(), List.of()));
        int unknownBefore = audit("unknown").size();
        String unknown = "cat_" + UUID.randomUUID();

        assertProblem(create(admin, body("name", name)), 409, "CATEGORY_NAME_EXISTS");
        assertProblem(create(admin, body("name", unique(), "parentId", full)), 409, "CATEGORY_HAS_PRODUCTS");
        HttpResponse<String> stale = rename(admin, parent, body("name", unique(), "expectedVersion", 7));
        assertProblem(stale, 409, "VERSION_CONFLICT");
        assertThat(json(stale).get("details").get("currentVersion").asLong()).isEqualTo(1);
        assertProblem(delete(admin, parent, "?expectedVersion=1"), 409, "CATEGORY_HAS_CHILDREN");
        assertProblem(delete(admin, full, "?expectedVersion=1"), 409, "CATEGORY_HAS_PRODUCTS");
        assertProblem(rename(admin, unknown, body("name", unique(), "expectedVersion", 1, "reason", REASON)),
                404, "NOT_FOUND");
        assertProblem(delete(admin, unknown, "?expectedVersion=1"), 404, "NOT_FOUND");

        assertThat(audit(parent)).containsExactly("CATEGORY_CREATE:SUCCESS:",
                "CATEGORY_UPDATE:DENIED:VERSION_CONFLICT", "CATEGORY_DELETE:DENIED:CATEGORY_HAS_CHILDREN");
        assertThat(audit(full)).containsExactly(
                "CATEGORY_CREATE:SUCCESS:", "CATEGORY_DELETE:DENIED:CATEGORY_HAS_PRODUCTS");
        assertThat(audit(unknown))
                .containsExactly("CATEGORY_UPDATE:DENIED:NOT_FOUND", "CATEGORY_DELETE:DENIED:NOT_FOUND");
        assertThat(audit("unknown").stream().skip(unknownBefore)).containsExactly(
                "CATEGORY_CREATE:DENIED:CATEGORY_NAME_EXISTS", "CATEGORY_CREATE:DENIED:CATEGORY_HAS_PRODUCTS");
        assertThat(events(parent)).isEqualTo(1);
        assertThat(events(child)).isEqualTo(1);
    }

    @Test
    void invalidRequestsAre400AndNotAudited() throws Exception {
        String root = createId(body("name", unique()));
        String second = createId(body("name", unique(), "parentId", root));
        String third = createId(body("name", unique(), "parentId", second));
        int before = auditRows();

        assertProblem(create(admin, body("name", unique(), "parentId", "cat_missing")), 400, "INVALID_REQUEST");
        assertProblem(create(admin, body("name", unique(), "parentId", "no such id")), 400, "INVALID_REQUEST");
        assertProblem(create(admin, body("name", unique(), "parentId", third)), 400, "INVALID_REQUEST");
        assertProblem(create(admin, body("name", "  ")), 400, "INVALID_REQUEST");
        assertProblem(create(admin, body()), 400, "INVALID_REQUEST");
        assertProblem(create(admin, body("name", unique(), "reason", "abc")), 400, "INVALID_REQUEST");
        assertProblem(rename(admin, root, body("name", unique())), 400, "INVALID_REQUEST");
        // Malformed content comes before the missing target.
        assertProblem(rename(admin, "cat_missing", body("name", "", "expectedVersion", 1)), 400, "INVALID_REQUEST");
        assertProblem(delete(admin, root, ""), 400, "INVALID_REQUEST");
        assertProblem(delete(admin, root, "?expectedVersion=abc"), 400, "INVALID_REQUEST");

        assertThat(auditRows()).isEqualTo(before);
    }

    @ParameterizedTest
    @ValueSource(strings = {"%E5%88%86%E9%A1%9E", "cat_00000000000000000000000000000000000000000000000000000000000000000"})
    void aMalformedIdNamesNothingAndIsNotStored(String id) throws Exception {
        int before = audit("unknown").size();

        assertProblem(delete(admin, id, "?expectedVersion=1"), 404, "NOT_FOUND");

        assertThat(audit("unknown")).hasSize(before + 1).last().isEqualTo("CATEGORY_DELETE:DENIED:NOT_FOUND");
    }

    @Test
    void onlyStaffWithThePermissionMayWrite() throws Exception {
        String id = createId(body("name", unique()));
        String powerless = account("STAFF");
        String buyer = account("BUYER", "BUYER");
        String buyerToken = TestTokens.buyer(buyer, "BUYER");

        assertProblem(create(powerless, body("name", unique())), 403, "FORBIDDEN");
        assertProblem(rename(powerless, id, body("name", unique(), "expectedVersion", 1)), 403, "FORBIDDEN");
        assertProblem(delete(powerless, id, "?expectedVersion=1"), 403, "FORBIDDEN");
        assertProblem(send("DELETE", buyerToken, "/" + id + "?expectedVersion=1", null), 403, "FORBIDDEN");
        assertProblem(send("DELETE", null, "/" + id + "?expectedVersion=1", null), 401, "UNAUTHENTICATED");

        assertThat(jdbc.queryForList("""
                SELECT action FROM mercato_iam.audit_logs WHERE actor_id = ? AND outcome = 'DENIED'
                """, String.class, powerless)).containsOnly("HTTP_ACCESS_DENIED").hasSize(3);
        assertThat(audit(id)).containsExactly("CATEGORY_CREATE:SUCCESS:");
        assertThat(events(id)).isEqualTo(1);
    }

    @Test
    void aChangeThatCannotBeAuditedIsRolledBack() throws Exception {
        String name = unique();
        String id = createId(body("name", name));
        jdbc.execute("""
                CREATE FUNCTION mercato_iam.refuse_update_audit() RETURNS trigger LANGUAGE plpgsql
                AS $$ BEGIN RAISE EXCEPTION 'audit store down'; END $$
                """);
        jdbc.execute("""
                CREATE TRIGGER refuse_update_audit BEFORE INSERT ON mercato_iam.audit_logs FOR EACH ROW
                WHEN (NEW.action = 'CATEGORY_UPDATE') EXECUTE FUNCTION mercato_iam.refuse_update_audit()
                """);
        try {
            assertProblem(rename(admin, id, body("name", unique(), "expectedVersion", 1)), 500, "INTERNAL_ERROR");
        } finally {
            jdbc.execute("DROP FUNCTION mercato_iam.refuse_update_audit() CASCADE");
        }

        assertThat(jdbc.queryForObject(
                "SELECT name FROM mercato_catalog.category WHERE category_id = ?", String.class, id)).isEqualTo(name);
        assertThat(events(id)).isEqualTo(1);
    }

    private String account(String realm, String... roles) {
        String accountId = UUID.randomUUID().toString();
        new AccountRows(jdbc).create(accountId, realm, "ACTIVE", roles);
        return accountId;
    }

    private static String unique() {
        return "分類 " + UUID.randomUUID();
    }

    private static Map<String, Object> body(Object... pairs) {
        Map<String, Object> body = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            body.put((String) pairs[i], pairs[i + 1]);
        }
        return body;
    }

    private String createId(Map<String, Object> body) throws Exception {
        HttpResponse<String> response = create(admin, body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return json(response).get("categoryId").asString();
    }

    private HttpResponse<String> create(String staffId, Map<String, Object> body) throws Exception {
        return send("POST", TestTokens.staff(staffId), "", body);
    }

    private HttpResponse<String> rename(String staffId, String id, Map<String, Object> body) throws Exception {
        return send("PUT", TestTokens.staff(staffId), "/" + id, body);
    }

    private HttpResponse<String> delete(String staffId, String id, String query) throws Exception {
        return send("DELETE", TestTokens.staff(staffId), "/" + id + query, null);
    }

    private HttpResponse<String> send(String method, String token, String path, Map<String, Object> body)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + PATH + path))
                .header("Content-Type", "application/json")
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)));
        if (token != null) {
            request.header("Authorization", "Bearer " + token);
        }
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode json(HttpResponse<String> response) {
        return objectMapper.readTree(response.body());
    }

    private void assertProblem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type")).hasValueSatisfying(
                type -> assertThat(type).startsWith("application/problem+json"));
        assertThat(json(response).get("code").asString()).isEqualTo(code);
        assertThat(json(response).get("correlationId").asString()).isNotBlank();
    }

    /** {@code action:outcome:code} of every audit row about one resource, oldest first. */
    private List<String> audit(String resourceId) {
        return jdbc.queryForList("""
                SELECT action || ':' || outcome || ':' || coalesce(metadata ->> 'code', '')
                FROM mercato_iam.audit_logs WHERE resource_type = 'category' AND resource_id = ?
                ORDER BY created_at, audit_id
                """, String.class, resourceId);
    }

    private JsonNode state(String resourceId, String action, String column) {
        String state = jdbc.queryForObject("SELECT " + column + "::text FROM mercato_iam.audit_logs"
                + " WHERE resource_id = ? AND action = ?", String.class, resourceId, action);
        return state == null ? null : objectMapper.readTree(state);
    }

    private JsonNode categoryState(String name, long version) {
        return objectMapper.readTree(objectMapper.writeValueAsString(
                body("name", name, "parentId", null, "version", version)));
    }

    private int auditRows() {
        return jdbc.queryForObject("SELECT count(*) FROM mercato_iam.audit_logs", Integer.class);
    }

    private int events(String categoryId) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM mercato_outbox.outbox_events WHERE aggregate_id = ?", Integer.class,
                categoryId);
    }
}

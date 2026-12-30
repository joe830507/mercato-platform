package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Runs the staff import and database authorization against a real Keycloak with this repository's realms.
 * The realms are imported unchanged except for a client that may use password grants, because the real clients
 * forbid them, and a known secret for {@code mercato-iam-sync}. TOTP and the login pages are therefore not covered.
 */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.opentelemetry.logging.export.otlp.enabled=false",
                "mercato.security.authorization-source=database"
        }
)
class KeycloakIntegrationTest {

    private static final Path REALMS = Path.of("../../mercato-infra/local/keycloak");
    private static final String TEST_CLIENT = "mercato-test";
    private static final String SYNC_SECRET = "test-only-sync-secret";
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @Container
    @SuppressWarnings("resource")
    static final GenericContainer<?> KEYCLOAK =
            new GenericContainer<>(DockerImageName.parse("quay.io/keycloak/keycloak:26.8.4"))
                    .withCommand("start-dev", "--import-realm")
                    .withEnv("KC_HEALTH_ENABLED", "true")
                    .withCopyToContainer(realm("mercato-buyer"), "/opt/keycloak/data/import/mercato-buyer-realm.json")
                    .withCopyToContainer(realm("mercato-staff"), "/opt/keycloak/data/import/mercato-staff-realm.json")
                    .withExposedPorts(8080, 9000)
                    .waitingFor(Wait.forHttp("/health/ready").forPort(9000).withStartupTimeout(Duration.ofMinutes(4)));

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
        registry.add("mercato.security.buyer.issuer-uri", () -> issuer("mercato-buyer"));
        registry.add("mercato.security.staff.issuer-uri", () -> issuer("mercato-staff"));
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void realTokensWorkOnceStaffIsImported() throws Exception {
        String buyer = accessToken("mercato-buyer", "buyer-local-dev", "buyer-local-dev-only");
        String admin = accessToken("mercato-staff", "admin-local-dev", "admin-local-dev-only");
        String operator = accessToken("mercato-staff", "operator-local-dev", "operator-local-dev-only");

        JsonNode me = JSON.readTree(TestTokens.get(port, "/api/v1/me", buyer).body());
        assertThat(me.get("accountId").asString()).isEqualTo(claims(buyer).get("sub").asString());
        assertThat(me.get("displayName").asString()).isEqualTo("Local Buyer");
        assertThat(strings(me.get("roles"))).containsExactly("BUYER");
        assertThat(jdbc.queryForObject("SELECT email FROM mercato_iam.accounts WHERE realm_type = 'BUYER'", String.class))
                .isEqualTo("buyer-local-dev@example.invalid");
        assertThat(TestTokens.get(port, "/api/v1/admin/me", buyer).statusCode()).isEqualTo(403);
        assertThat(TestTokens.get(port, "/api/v1/me", admin).statusCode()).isEqualTo(403);

        assertThat(TestTokens.get(port, "/api/v1/admin/me", admin).statusCode()).as("before the import").isEqualTo(403);
        importStaff();
        assertThat(jdbc.queryForList("""
                SELECT email, accounts.display_name, status, role_code FROM mercato_iam.accounts
                JOIN mercato_iam.account_roles USING (account_id) JOIN mercato_iam.roles USING (role_id)
                WHERE accounts.realm_type = 'STAFF' ORDER BY email
                """)).containsExactly(
                Map.of("email", "admin-local-dev@example.invalid", "display_name", "Local Admin",
                        "status", "ACTIVE", "role_code", "SUPER_ADMIN"),
                Map.of("email", "operator-local-dev@example.invalid", "display_name", "Local Operator",
                        "status", "ACTIVE", "role_code", "OPS_ADMIN"));

        assertThat(TestTokens.get(port, "/api/v1/admin/audit-logs", admin).statusCode()).isEqualTo(200);
        assertThat(TestTokens.get(port, "/api/v1/admin/audit-logs", operator).statusCode()).isEqualTo(403);
        assertThat(TestTokens.get(port, "/api/v1/admin/outbox/events?status=FAILED", operator).statusCode()).isEqualTo(200);

        // Repeating the import must not undo what administrators changed in the meantime.
        jdbc.update("UPDATE mercato_iam.accounts SET status = 'DISABLED' WHERE account_id = ?",
                claims(operator).get("sub").asString());
        jdbc.update("DELETE FROM mercato_iam.account_roles WHERE account_id = ?", claims(admin).get("sub").asString());
        importStaff();
        assertThat(TestTokens.get(port, "/api/v1/admin/me", operator).body()).contains("ACCOUNT_NOT_ACTIVE");
        assertThat(TestTokens.get(port, "/api/v1/admin/me", admin).body()).contains("FORBIDDEN");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM mercato_iam.audit_logs WHERE action = 'STAFF_ACCOUNT_IMPORT'", Integer.class))
                .isEqualTo(2);

        // The correction documented in mercato-infra/local/IAM.md.
        String adminId = claims(admin).get("sub").asString();
        jdbc.update("DELETE FROM mercato_iam.account_roles WHERE account_id = ? AND realm_type = 'STAFF'", adminId);
        jdbc.update("DELETE FROM mercato_iam.accounts WHERE account_id = ? AND realm_type = 'STAFF'", adminId);
        importStaff();
        assertThat(TestTokens.get(port, "/api/v1/admin/audit-logs", admin).statusCode()).isEqualTo(200);
    }

    /** Starts the application the way the documented command does. */
    private static void importStaff() {
        ConfigurableApplicationContext context = new SpringApplicationBuilder(MercatoApplication.class)
                .web(WebApplicationType.NONE)
                .run(
                        "--mercato.iam.staff-import.enabled=1",
                        "--mercato.iam.staff-import.client-secret=" + SYNC_SECRET,
                        "--mercato.security.staff.issuer-uri=" + issuer("mercato-staff"),
                        "--spring.datasource.url=" + POSTGRES.getJdbcUrl(),
                        "--spring.datasource.username=" + POSTGRES.getUsername(),
                        "--spring.datasource.password=" + POSTGRES.getPassword(),
                        "--spring.data.redis.host=" + REDIS.getHost(),
                        "--spring.data.redis.port=" + REDIS.getMappedPort(6379),
                        "--mercato.outbox.relay-scheduling-enabled=false",
                        "--management.otlp.metrics.export.enabled=false",
                        "--management.tracing.export.otlp.enabled=false",
                        "--management.opentelemetry.logging.export.otlp.enabled=false"
                );
        assertThat(MercatoApplication.ranStaffImport(context)).isTrue();
        assertThat(SpringApplication.exit(context)).isZero();
    }

    private static String issuer(String realm) {
        return "http://" + KEYCLOAK.getHost() + ":" + KEYCLOAK.getMappedPort(8080) + "/realms/" + realm;
    }

    private static String accessToken(String realm, String username, String password) throws Exception {
        String form = Map.of(
                "grant_type", "password", "client_id", TEST_CLIENT, "scope", "openid",
                "username", username, "password", password
        ).entrySet().stream()
                .map(field -> field.getKey() + "=" + URLEncoder.encode(field.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        HttpResponse<String> response = HTTP.send(
                HttpRequest.newBuilder(URI.create(issuer(realm) + "/protocol/openid-connect/token"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JSON.readTree(response.body()).get("access_token").asString();
    }

    private static JsonNode claims(String token) {
        return JSON.readTree(Base64.getUrlDecoder().decode(token.split("\\.")[1]));
    }

    private static List<String> strings(JsonNode array) {
        return array.valueStream().map(JsonNode::asString).toList();
    }

    private static Transferable realm(String name) {
        try {
            ObjectNode realm = (ObjectNode) JSON.readTree(Files.readString(REALMS.resolve(name + "-realm.json")));
            ObjectNode testClient = null;
            for (JsonNode client : realm.withArray("clients")) {
                if (client.get("publicClient").asBoolean() && testClient == null) {
                    testClient = ((ObjectNode) client).deepCopy();
                }
                if ("mercato-iam-sync".equals(client.get("clientId").asString())) {
                    ((ObjectNode) client).put("secret", SYNC_SECRET);
                }
            }
            testClient.put("clientId", TEST_CLIENT).put("directAccessGrantsEnabled", true);
            realm.withArray("clients").add(testClient);
            return Transferable.of(JSON.writeValueAsString(realm));
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}

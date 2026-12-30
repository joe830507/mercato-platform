package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Runs the staff import and database authorization against a real Keycloak with this repository's realms.
 */
@Tag("keycloak")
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

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @Container
    static final TestKeycloak KEYCLOAK = new TestKeycloak();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
        registry.add("mercato.security.buyer.issuer-uri", () -> KEYCLOAK.issuer("mercato-buyer"));
        registry.add("mercato.security.staff.issuer-uri", () -> KEYCLOAK.issuer("mercato-staff"));
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void realTokensWorkOnceStaffIsImported() throws Exception {
        String buyer = KEYCLOAK.accessToken("mercato-buyer", "buyer-local-dev", "buyer-local-dev-only");
        String admin = KEYCLOAK.accessToken("mercato-staff", "admin-local-dev", "admin-local-dev-only");
        String operator = KEYCLOAK.accessToken("mercato-staff", "operator-local-dev", "operator-local-dev-only");

        JsonNode me = JSON.readTree(TestTokens.get(port, "/api/v1/me", buyer).body());
        assertThat(me.get("accountId").asString()).isEqualTo(TestKeycloak.claims(buyer).get("sub").asString());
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
                TestKeycloak.claims(operator).get("sub").asString());
        jdbc.update("DELETE FROM mercato_iam.account_roles WHERE account_id = ?", TestKeycloak.claims(admin).get("sub").asString());
        importStaff();
        assertThat(TestTokens.get(port, "/api/v1/admin/me", operator).body()).contains("ACCOUNT_NOT_ACTIVE");
        assertThat(TestTokens.get(port, "/api/v1/admin/me", admin).body()).contains("FORBIDDEN");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM mercato_iam.audit_logs WHERE action = 'STAFF_ACCOUNT_IMPORT'", Integer.class))
                .isEqualTo(2);

        // The correction documented in mercato-infra/local/IAM.md.
        String adminId = TestKeycloak.claims(admin).get("sub").asString();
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
                        "--mercato.iam.staff-import.client-secret=" + TestKeycloak.SYNC_SECRET,
                        "--mercato.security.staff.issuer-uri=" + KEYCLOAK.issuer("mercato-staff"),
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
        assertThat(MercatoApplication.ranOneOffCommand(context)).isTrue();
        assertThat(SpringApplication.exit(context)).isZero();
    }

    private static List<String> strings(JsonNode array) {
        return array.valueStream().map(JsonNode::asString).toList();
    }
}

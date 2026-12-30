package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Stops its own PostgreSQL container, so it holds a single test. */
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
class AuthorizationOutageIntegrationTest {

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
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void slowOrUnreachableDatabaseReturns503() throws Exception {
        String staff = UUID.randomUUID().toString();
        new AccountRows(jdbc).create(staff, "STAFF", "ACTIVE", "SUPER_ADMIN");
        String staffToken = TestTokens.staff(staff, "ADMIN");
        String buyerToken = TestTokens.buyer(UUID.randomUUID().toString(), "BUYER");
        assertThat(TestTokens.get(port, "/api/v1/admin/me", staffToken).statusCode()).isEqualTo(200);

        new TransactionTemplate(transactionManager).executeWithoutResult(transaction -> {
            jdbc.execute("LOCK TABLE mercato_iam.accounts IN ACCESS EXCLUSIVE MODE");
            assertUnavailable("/api/v1/admin/me", staffToken);
        });
        assertThat(TestTokens.get(port, "/api/v1/admin/me", staffToken).statusCode()).isEqualTo(200);

        POSTGRES.stop();
        long start = System.nanoTime();
        assertUnavailable("/api/v1/admin/me", staffToken);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
        assertUnavailable("/api/v1/me", buyerToken);
        assertThat(TestTokens.get(port, "/api/v1/admin/me", buyerToken).statusCode())
                .as("the wrong realm is refused without the database").isEqualTo(403);
    }

    private void assertUnavailable(String path, String token) {
        try {
            HttpResponse<String> response = TestTokens.get(port, path, token);
            assertThat(response.statusCode()).as(path).isEqualTo(503);
            JsonNode problem = objectMapper.readTree(response.body());
            assertThat(problem.get("code").asString()).isEqualTo("SERVICE_UNAVAILABLE");
            assertThat(problem.get("correlationId").asString())
                    .isEqualTo(response.headers().firstValue("X-Correlation-Id").orElseThrow());
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }
}

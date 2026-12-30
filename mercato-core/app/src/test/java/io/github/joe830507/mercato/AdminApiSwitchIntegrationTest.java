package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Starts the whole application with different values of {@code mercato.iam.admin-api.enabled}. */
@Testcontainers
class AdminApiSwitchIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @ParameterizedTest
    @ValueSource(strings = {"token", "shadow"})
    void theApplicationDoesNotStartUnlessTheDatabaseDecides(String source) {
        assertThatThrownBy(() -> start(
                "mercato.iam.admin-api.enabled=true", "mercato.security.authorization-source=" + source).close())
                .hasStackTraceContaining("requires mercato.security.authorization-source=database");
    }

    @Test
    void theApiDoesNotExistByDefault() throws Exception {
        try (ConfigurableApplicationContext context = start("mercato.security.authorization-source=database")) {
            String admin = UUID.randomUUID().toString();
            new AccountRows(context.getBean(JdbcTemplate.class)).create(admin, "STAFF", "ACTIVE", "SUPER_ADMIN");
            int port = context.getEnvironment().getRequiredProperty("local.server.port", Integer.class);

            assertThat(TestTokens.get(port, "/api/v1/admin/me", TestTokens.staff(admin)).statusCode()).isEqualTo(200);
            assertThat(TestTokens.get(port, "/api/v1/admin/iam/accounts?realmType=STAFF", TestTokens.staff(admin))
                    .statusCode()).isEqualTo(404);
            for (String path : List.of("staff-accounts", "accounts/" + admin + "/setup-email",
                    "accounts/" + admin + "/unlock")) {
                assertThat(TestTokens.post(port, "/api/v1/admin/iam/" + path, TestTokens.staff(admin),
                        "{\"reason\": \"integration test\"}").statusCode()).as(path).isEqualTo(404);
            }
            assertThat(TestTokens.get(port, "/api/v1/admin/iam/roles", TestTokens.staff(admin)).statusCode())
                    .isEqualTo(404);
        }
    }

    private static ConfigurableApplicationContext start(String... properties) {
        List<String> arguments = new ArrayList<>(List.of(
                "server.port=0",
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.opentelemetry.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + TestTokens.BUYER_ISSUER,
                "mercato.security.staff.issuer-uri=" + TestTokens.STAFF_ISSUER));
        MercatoContainers.registerProperties(
                (name, value) -> arguments.add(name + "=" + value.get()), POSTGRES, REDIS);
        arguments.addAll(List.of(properties));
        return new SpringApplicationBuilder(MercatoApplication.class, TestTokens.Decoders.class)
                .run(arguments.stream().map(argument -> "--" + argument).toArray(String[]::new));
    }
}

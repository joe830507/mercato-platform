package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Full-application startup guard tests for {@code mercato.payment.provider} and timeout bounds (PAY-QA-13).
 */
@Testcontainers
class PaymentProviderStartupGuardIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @BeforeEach
    void dropMockPspSchema() throws SQLException {
        try (Connection conn = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement st = conn.createStatement()) {
            st.execute("DROP SCHEMA IF EXISTS mercato_mock_psp CASCADE");
        }
    }

    @ParameterizedTest
    @CsvSource({
            "mock, ''",
            "mock, prod",
            "mock, staging",
            "mock, 'local,prod'",
            "foo, local"
    })
    void unsafeProviderOrProfileFailsBeforeDatabaseAndFlyway(String provider, String profilesCsv) throws Exception {
        // Point at an unreachable DB port to prove the BeanFactoryPostProcessor fails BEFORE connecting to PostgreSQL.
        List<String> args = new ArrayList<>(List.of(
                "server.port=0",
                "spring.datasource.url=jdbc:postgresql://127.0.0.1:1/nonexistent",
                "mercato.payment.provider=" + provider,
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + TestTokens.BUYER_ISSUER,
                "mercato.security.staff.issuer-uri=" + TestTokens.STAFF_ISSUER));
        if (!profilesCsv.isBlank()) {
            args.add("spring.profiles.active=" + profilesCsv);
        }

        assertThatThrownBy(() -> new SpringApplicationBuilder(MercatoApplication.class, TestTokens.Decoders.class)
                .run(args.stream().map(a -> "--" + a).toArray(String[]::new))
                .close())
                .hasStackTraceContaining("mercato.payment.provider");

        // Also verify against the real container that mercato_mock_psp schema does not exist.
        assertThat(mockPspSchemaExists()).isFalse();
    }

    @Test
    void providerNoneStartsWithoutMockPspSchema() throws Exception {
        try (ConfigurableApplicationContext context = start(null, "mercato.payment.provider=none")) {
            assertThat(context.getBeansOfType(
                    Class.forName("io.github.joe830507.mercato.payment.internal.gateway.PaymentGateway"))).isEmpty();
        }
        assertThat(mockPspSchemaExists()).isFalse();

        try (ConfigurableApplicationContext context = start("prod", "mercato.payment.provider=none")) {
            assertThat(context.getBeansOfType(
                    Class.forName("io.github.joe830507.mercato.payment.internal.gateway.PaymentGateway"))).isEmpty();
        }
        assertThat(mockPspSchemaExists()).isFalse();
    }

    @Test
    void outOfRangeTimeoutsFailStartup() {
        assertThatThrownBy(() -> start(null, "mercato.payment.gateway.timeout=31s").close())
                .hasStackTraceContaining("mercato.payment.gateway.timeout");

        assertThatThrownBy(() -> start(null, "mercato.payment.refund.lease=39s").close())
                .hasStackTraceContaining("mercato.payment.refund.lease");
    }

    @ParameterizedTest
    @CsvSource({
            "test",
            "local",
            "'local,test'"
    })
    void providerMockStartsWithAllowedProfilesAndMigratesIsolatedSchema(String profilesCsv) throws Exception {
        try (ConfigurableApplicationContext context = start(profilesCsv, "mercato.payment.provider=mock")) {
            Class<?> gatewayType = Class.forName("io.github.joe830507.mercato.payment.internal.gateway.PaymentGateway");
            Object gatewayBean = context.getBean(gatewayType);
            assertThat(gatewayBean.getClass().getSimpleName()).isEqualTo("GuardedPaymentGateway");
        }
        assertThat(mockPspSchemaExists()).isTrue();
    }

    private static ConfigurableApplicationContext start(String profilesCsv, String... properties) {
        List<String> arguments = new ArrayList<>(List.of(
                "server.port=0",
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + TestTokens.BUYER_ISSUER,
                "mercato.security.staff.issuer-uri=" + TestTokens.STAFF_ISSUER));
        if (profilesCsv != null && !profilesCsv.isBlank()) {
            arguments.add("spring.profiles.active=" + profilesCsv);
        }
        MercatoContainers.registerProperties(
                (name, value) -> arguments.add(name + "=" + value.get()), POSTGRES, REDIS);
        arguments.addAll(List.of(properties));
        return new SpringApplicationBuilder(MercatoApplication.class, TestTokens.Decoders.class)
                .run(arguments.stream().map(argument -> "--" + argument).toArray(String[]::new));
    }

    private static boolean mockPspSchemaExists() throws SQLException {
        try (Connection conn = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             PreparedStatement ps = conn.prepareStatement(
                     "SELECT 1 FROM information_schema.schemata WHERE schema_name = 'mercato_mock_psp'");
             ResultSet rs = ps.executeQuery()) {
            return rs.next();
        }
    }
}

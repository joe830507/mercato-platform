package io.github.joe830507.mercato.payment.internal.mockpsp;

import io.github.joe830507.mercato.payment.internal.gateway.PaymentGateway;
import java.time.Clock;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Registers Mock PSP beans and runs its isolated Flyway migration only when {@code mercato.payment.provider=mock}.
 * The Flyway instance is not registered as a Spring bean so it cannot interfere with {@code ModuleFlywayConfiguration}.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "mercato.payment.provider", havingValue = "mock")
public class MockPspConfiguration {

    static final String SCHEMA = "mercato_mock_psp";
    static final String MIGRATION_LOCATION = "classpath:mock-psp/migration";

    @Bean
    MockPspControl mockPspControl(
            DataSource dataSource,
            JdbcClient jdbcClient,
            PlatformTransactionManager transactionManager,
            Clock clock) {
        migrateMockPspSchema(dataSource);
        return new MockPspControl(jdbcClient, transactionManager, clock);
    }

    @Bean
    PaymentGateway mockPspPaymentGateway(
            JdbcClient jdbcClient,
            PlatformTransactionManager transactionManager,
            Clock clock,
            MockPspControl control) {
        return new MockPspPaymentGateway(jdbcClient, transactionManager, clock, control);
    }

    private static void migrateMockPspSchema(DataSource dataSource) {
        Flyway.configure()
                .dataSource(dataSource)
                .schemas(SCHEMA)
                .defaultSchema(SCHEMA)
                .createSchemas(true)
                .locations(MIGRATION_LOCATION)
                .validateMigrationNaming(true)
                .load()
                .migrate();
    }
}

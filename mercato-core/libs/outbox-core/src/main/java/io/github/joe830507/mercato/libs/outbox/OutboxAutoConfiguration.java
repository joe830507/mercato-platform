package io.github.joe830507.mercato.libs.outbox;

import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.time.Clock;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

/**
 * Spring Boot auto-configuration for transactional Outbox &amp; Inbox components.
 */
@AutoConfiguration(afterName = {
        "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.JdbcTemplateAutoConfiguration",
        "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
        "org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration",
        "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration"
})
@EnableConfigurationProperties(OutboxProperties.class)
@ConditionalOnBean({DataSource.class, NamedParameterJdbcTemplate.class, PlatformTransactionManager.class})
public class OutboxAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public UuidV7Generator uuidV7Generator(ObjectProvider<Clock> clockProvider) {
        return new UuidV7Generator(clockProvider.getIfAvailable(Clock::systemUTC));
    }

    @Bean
    @ConditionalOnMissingBean(EventPublisher.class)
    public InProcessEventPublisher inProcessEventPublisher(
            PlatformTransactionManager transactionManager,
            NamedParameterJdbcTemplate jdbcTemplate,
            ObjectProvider<OpenTelemetry> telemetry
    ) {
        return new InProcessEventPublisher(transactionManager, jdbcTemplate.getJdbcOperations(),
                telemetry.getIfAvailable(OpenTelemetry::noop));
    }

    @Bean
    @ConditionalOnMissingBean
    public OutboxWriter outboxWriter(
            NamedParameterJdbcTemplate jdbcTemplate,
            ObjectProvider<ObjectMapper> objectMapperProvider,
            ObjectProvider<Clock> clockProvider,
            OutboxProperties properties
    ) {
        return new OutboxWriter(
                jdbcTemplate,
                objectMapperProvider.getIfAvailable(ObjectMapper::new),
                clockProvider.getIfAvailable(Clock::systemUTC),
                properties
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public InboxGuard inboxGuard(
            NamedParameterJdbcTemplate jdbcTemplate,
            ObjectProvider<Clock> clockProvider,
            OutboxProperties properties
    ) {
        return new InboxGuard(
                jdbcTemplate,
                clockProvider.getIfAvailable(Clock::systemUTC),
                properties
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public OutboxRelay outboxRelay(
            NamedParameterJdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            EventPublisher eventPublisher,
            ObjectProvider<Clock> clockProvider,
            ObjectProvider<MeterRegistry> meterRegistryProvider,
            OutboxProperties properties
    ) {
        return new OutboxRelay(
                jdbcTemplate,
                transactionManager,
                eventPublisher,
                clockProvider.getIfAvailable(Clock::systemUTC),
                meterRegistryProvider.getIfAvailable(SimpleMeterRegistry::new),
                properties
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public OutboxBacklogMetrics outboxBacklogMetrics(
            NamedParameterJdbcTemplate jdbcTemplate,
            ObjectProvider<Clock> clockProvider,
            ObjectProvider<MeterRegistry> meterRegistryProvider,
            ObjectProvider<InProcessEventPublisher> publisherProvider,
            OutboxProperties properties
    ) {
        return new OutboxBacklogMetrics(
                jdbcTemplate,
                clockProvider.getIfAvailable(Clock::systemUTC),
                meterRegistryProvider.getIfAvailable(SimpleMeterRegistry::new),
                publisherProvider,
                properties
        );
    }

    @Bean
    @ConditionalOnMissingBean
    public OutboxReplayService outboxReplayService(
            NamedParameterJdbcTemplate jdbcTemplate,
            PlatformTransactionManager transactionManager,
            ObjectProvider<Clock> clockProvider,
            OutboxProperties properties
    ) {
        return new OutboxReplayService(
                jdbcTemplate,
                transactionManager,
                clockProvider.getIfAvailable(Clock::systemUTC),
                properties
        );
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @ConditionalOnProperty(name = "mercato.outbox.relay-scheduling-enabled", havingValue = "true")
    static class OutboxSchedulingConfiguration {

        @Bean
        OutboxRelayScheduler outboxRelayScheduler(OutboxRelay outboxRelay) {
            return new OutboxRelayScheduler(outboxRelay);
        }
    }
}

package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.libs.eventenvelope.Money;
import io.github.joe830507.mercato.libs.outbox.EventPublisher;
import io.github.joe830507.mercato.libs.outbox.InboxGuard;
import io.github.joe830507.mercato.libs.outbox.OutboxRelay;
import io.github.joe830507.mercato.libs.outbox.OutboxReplayService;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.logging.export.otlp.enabled=false"
        }
)
class MercatoApplicationIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class DatabaseDependentProbeConfiguration {

        @Bean
        @DependsOnDatabaseInitialization
        String databaseDependentProbe() {
            return "initialized-after-flyway";
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private OpenTelemetry openTelemetry;

    @Autowired
    private Clock clock;

    @Autowired
    private ConfigurableListableBeanFactory beanFactory;

    @Autowired
    private OutboxWriter outboxWriter;

    @Autowired
    private OutboxRelay outboxRelay;

    @Autowired
    private InboxGuard inboxGuard;

    @Autowired
    private OutboxReplayService outboxReplayService;

    @Autowired
    private EventPublisher eventPublisher;

    @Autowired
    private MeterRegistry meterRegistry;

    @Test
    void allDiscoveredModuleSchemasAndFlywayHistoriesExist() {
        java.util.List<String> discoveredModules = ModuleFlywayConfiguration.discoverMigrationModules();
        assertThat(discoveredModules)
                .as("Dynamic Flyway discovery must include all 7 baseline domain modules")
                .containsAll(ModuleFlywayConfiguration.BASELINE_DOMAIN_MODULES);

        for (String module : discoveredModules) {
            String schema = "mercato_" + module;

            Integer schemaCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name = ?",
                    Integer.class,
                    schema
            );
            assertThat(schemaCount)
                    .as("Schema %s should exist", schema)
                    .isEqualTo(1);

            Integer historyTableCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = ? AND table_name = 'flyway_schema_history'",
                    Integer.class,
                    schema
            );
            assertThat(historyTableCount)
                    .as("Schema %s should have its own flyway_schema_history table", schema)
                    .isEqualTo(1);

            Integer appliedMigrationCount = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM " + schema
                            + ".flyway_schema_history WHERE (version = '1' OR (version IS NULL AND type = 'SQL')) AND success = true",
                    Integer.class
            );
            assertThat(appliedMigrationCount)
                    .as("Schema %s should have at least one Flyway migration applied", schema)
                    .isGreaterThanOrEqualTo(1);
        }
    }

    @Test
    void moduleFlywayInitializerParticipatesInDatabaseInitializationOrdering() {
        BeanDefinition probeDef = beanFactory.getBeanDefinition("databaseDependentProbe");
        assertThat(probeDef.getDependsOn())
                .as("@DependsOnDatabaseInitialization beans must automatically depend on moduleFlywayMigrationInitializer")
                .contains("moduleFlywayMigrationInitializer");
    }

    @Test
    void utcClockBeanIsInjectable() {
        assertThat(clock).isNotNull();
        assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
    }

    @Test
    void jackson3ObjectMapperSerializesAndDeserializesCleanly() {
        assertThat(objectMapper.getClass().getName()).startsWith("tools.jackson.");

        Money original = new Money(128000L, "TWD");
        String json = objectMapper.writeValueAsString(original);
        Money roundTripped = objectMapper.readValue(json, Money.class);

        assertThat(roundTripped).isEqualTo(original);
    }

    @Test
    void openTelemetryAndRedisInitializeCleanly() {
        assertThat(openTelemetry).isNotNull();
        assertThat(io.github.joe830507.mercato.libs.observability.OtlpLogbackAppender.installed())
                .isSameAs(openTelemetry);

        stringRedisTemplate.opsForValue().set("mercato:smoke:key", "ok");
        assertThat(stringRedisTemplate.opsForValue().get("mercato:smoke:key")).isEqualTo("ok");
    }

    @Test
    void outboxAutoConfigurationAndTablesInitializeCleanly() {
        assertThat(outboxWriter).isNotNull();
        assertThat(outboxRelay).isNotNull();
        assertThat(inboxGuard).isNotNull();
        assertThat(outboxReplayService).isNotNull();
        assertThat(eventPublisher).isNotNull();
        assertThat(meterRegistry.find(OutboxRelay.FAILED_METRIC_NAME).counter())
                .as("OutboxRelay must register %s on the application MeterRegistry", OutboxRelay.FAILED_METRIC_NAME)
                .isNotNull();

        Integer outboxTables = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM information_schema.tables
                WHERE table_schema = 'mercato_outbox'
                  AND table_name IN ('outbox_events', 'processed_events', 'outbox_partitions')
                """,
                Integer.class
        );
        assertThat(outboxTables).isEqualTo(3);

        Integer outboxV2Applied = jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM mercato_outbox.flyway_schema_history
                WHERE version = '2' AND success = true
                """,
                Integer.class
        );
        assertThat(outboxV2Applied).isEqualTo(1);
    }

    @Test
    void actuatorHealthReturnsUp() throws Exception {
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/actuator/health"))
                .GET()
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"status\":\"UP\"");
    }
}

package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.inventory.api.CheckoutOrderLookup;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Starts the whole application with {@code mercato.inventory.orphan-scan.enabled} off and on. */
@Testcontainers
class OrphanScanSwitchIntegrationTest {

    private static final String JOB_BEAN = "orphanReservationScanJob";

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    /** Not a configuration class, so that component scanning does not give every test this bean. */
    static class StandInForOrdering {

        @Bean
        CheckoutOrderLookup checkoutOrderLookup() {
            return checkoutIds -> Map.of();
        }
    }

    @Test
    void theScanIsOffByDefaultAndNeedsNoLookup() {
        try (ConfigurableApplicationContext context = start(List.of())) {
            assertThat(context.containsBean(JOB_BEAN)).isFalse();
        }
    }

    @Test
    void theApplicationDoesNotStartWithTheScanOnButNoLookup() {
        assertThatThrownBy(() -> start(List.of(), "mercato.inventory.orphan-scan.enabled=true").close())
                .hasStackTraceContaining("No qualifying bean of type")
                .hasStackTraceContaining(CheckoutOrderLookup.class.getName());
    }

    @Test
    void theScanStartsOnceThereIsALookup() {
        try (ConfigurableApplicationContext context = start(
                List.of(StandInForOrdering.class), "mercato.inventory.orphan-scan.enabled=true")) {
            assertThat(context.containsBean(JOB_BEAN)).isTrue();
        }
    }

    private static ConfigurableApplicationContext start(List<Class<?>> extraSources, String... properties) {
        List<String> arguments = new ArrayList<>(List.of(
                "server.port=0",
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + TestTokens.BUYER_ISSUER,
                "mercato.security.staff.issuer-uri=" + TestTokens.STAFF_ISSUER));
        MercatoContainers.registerProperties(
                (name, value) -> arguments.add(name + "=" + value.get()), POSTGRES, REDIS);
        arguments.addAll(List.of(properties));
        List<Class<?>> sources = new ArrayList<>(List.of(MercatoApplication.class, TestTokens.Decoders.class));
        sources.addAll(extraSources);
        return new SpringApplicationBuilder(sources.toArray(Class<?>[]::new))
                .run(arguments.stream().map(argument -> "--" + argument).toArray(String[]::new));
    }
}

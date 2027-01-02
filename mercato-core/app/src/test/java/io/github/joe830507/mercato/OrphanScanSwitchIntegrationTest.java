package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.inventory.api.CheckoutOrderLookup;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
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

    /** Simulate a deployment missing the ordering adapter, only for the startup guard test. */
    static class WithoutLookup {

        @Bean
        static BeanFactoryPostProcessor removeLookup() {
            return factory -> {
                for (String name : factory.getBeanNamesForType(CheckoutOrderLookup.class)) {
                    ((BeanDefinitionRegistry) factory).removeBeanDefinition(name);
                }
            };
        }
    }

    @Test
    void theScanIsOffByDefaultEvenWithOrderingPresent() {
        try (ConfigurableApplicationContext context = start(List.of())) {
            assertThat(context.getBeansOfType(CheckoutOrderLookup.class)).hasSize(1);
            assertThat(context.containsBean(JOB_BEAN)).isFalse();
        }
    }

    @Test
    void theApplicationDoesNotStartWithTheScanOnButNoLookup() {
        assertThatThrownBy(() -> start(List.of(WithoutLookup.class), "mercato.inventory.orphan-scan.enabled=true").close())
                .hasStackTraceContaining("No qualifying bean of type")
                .hasStackTraceContaining(CheckoutOrderLookup.class.getName());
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

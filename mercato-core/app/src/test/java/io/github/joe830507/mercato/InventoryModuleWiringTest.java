package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.inventory.api.ReserveResult;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.inventory.api.StockLevel;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** The assembled application supplies what inventory needs, including savepoint support. */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.opentelemetry.logging.export.otlp.enabled=false"
        }
)
class InventoryModuleWiringTest {

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    @Autowired
    private InventoryModuleApi inventory;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void refusedReservationDoesNotPoisonTheCallersTransaction() {
        inventory.adjustStock(new StockAdjustment("adj_1", "sel_self_operated", "sku_1", 1, "initial stock"));

        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            assertThat(inventory.reserve("chk_1", List.of(new ReservationLine("sku_1", 2))).outcome())
                    .isEqualTo(ReserveResult.Outcome.OUT_OF_STOCK);
            assertThat(inventory.reserve("chk_2", List.of(new ReservationLine("sku_1", 1))).outcome())
                    .isEqualTo(ReserveResult.Outcome.RESERVED);
        });

        assertThat(inventory.findStock("sku_1"))
                .contains(new StockLevel("sku_1", "sel_self_operated", 0, 1));
    }
}

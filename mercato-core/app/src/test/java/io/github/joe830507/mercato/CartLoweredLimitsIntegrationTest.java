package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationPropertiesBean;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;

/** Carts filled before the limits were lowered (cart design, section 3.3). */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + TestTokens.BUYER_ISSUER,
                "mercato.security.staff.issuer-uri=" + TestTokens.STAFF_ISSUER,
                "mercato.security.authorization-source=database",
                "mercato.purchase-limits.max-distinct-skus=3",
                "mercato.purchase-limits.max-qty-per-sku=20"
        }
)
@Import(TestTokens.Decoders.class)
class CartLoweredLimitsIntegrationTest extends CartIntegrationTestBase {

    @Test
    void allThreeModulesBindTheSamePurchaseLimits(
            @Autowired ApplicationContext context) {
        var limits = ConfigurationPropertiesBean.getAll(context)
                .values().stream().filter(bean -> bean.getAnnotation().prefix().equals("mercato.purchase-limits"))
                .map(ConfigurationPropertiesBean::getInstance).toList();
        assertThat(limits).extracting(limit -> limit.getClass().getSimpleName())
                .containsExactlyInAnyOrder("CartLimits", "CheckoutLimits", "InventoryLimits");
        assertThat(limits).allSatisfy(limit -> assertThat(limit)
                .hasFieldOrPropertyWithValue("maxDistinctSkus", 3)
                .hasFieldOrPropertyWithValue("maxQtyPerSku", 20));
    }

    @Test
    void eachLimitOnlyStopsWhatIsOverIt() {
        Buyer buyer = buyer();
        String large = sku(100, 100);
        String small = sku(100, 100);
        seed(buyer, large, 60, 100, 1);
        seed(buyer, small, 10, 100, 1);
        for (int i = 0; i < 3; i++) {
            seed(buyer, "sku_seed_" + i, 1, 100, 1);
        }
        JsonNode cart = ok(view(buyer));
        assertThat(cart.get("distinctSkuCount").asInt()).isEqualTo(5);
        assertThat(cart.get("limits")).isEqualTo(json.readTree("{\"maxDistinctSkus\":3,\"maxQtyPerSku\":20}"));

        assertThat(problem(add(buyer, sku(100, 5), 1), 409, "CART_LIMIT_EXCEEDED").at("/details/limitType")
                .asString()).isEqualTo("DISTINCT_SKUS");
        ok(add(buyer, small, 5));
        ok(put(buyer, small, 20));
        ok(put(buyer, small, 10));
        assertThat(problem(put(buyer, small, 25), 400, "INVALID_REQUEST").at("/details/errors/0/code").asString())
                .isEqualTo("LIMIT_EXCEEDED");

        ok(put(buyer, large, 60));
        problem(put(buyer, large, 61), 409, "CART_LIMIT_EXCEEDED");
        problem(add(buyer, large, 1), 409, "CART_LIMIT_EXCEEDED");
        ok(put(buyer, large, 40));
        assertThat(quantity(buyer, large)).isEqualTo(40);
        ok(put(buyer, large, 15));
        assertThat(send("DELETE", ITEMS + "/" + large, buyer.token(), null).statusCode()).isEqualTo(204);
        assertThat(send("DELETE", CART, buyer.token(), null).statusCode()).isEqualTo(204);
    }
}

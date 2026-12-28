package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import io.github.joe830507.mercato.cart.api.CartDeductionLine;
import io.github.joe830507.mercato.cart.api.CartModuleApi;
import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.Category;
import io.github.joe830507.mercato.catalog.api.NewCategory;
import io.github.joe830507.mercato.catalog.api.NewProduct;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.iam.internal.security.IamSecurityConfiguration;
import io.github.joe830507.mercato.iam.internal.security.MercatoJwtDecoderRegistry;
import io.github.joe830507.mercato.inventory.api.AdjustmentOutcome;
import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.inventory.api.StockLevel;
import io.github.joe830507.mercato.libs.eventenvelope.Money;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Full-application HTTP integration tests for P0a Item 6 (Shopping Cart) covering C1–C11,
 * auth matrix, buyer isolation, price/stock/delist drift detection, concurrency over real HTTP,
 * and N4 cart deduction.
 */
@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "mercato.outbox.relay-scheduling-enabled=false",
                "management.otlp.metrics.export.enabled=false",
                "management.tracing.export.otlp.enabled=false",
                "management.opentelemetry.logging.export.otlp.enabled=false",
                "mercato.security.buyer.issuer-uri=" + CartIntegrationTest.BUYER_ISSUER,
                "mercato.security.buyer.expected-audience=" + CartIntegrationTest.BUYER_AUDIENCE,
                "mercato.security.staff.issuer-uri=" + CartIntegrationTest.STAFF_ISSUER,
                "mercato.security.staff.expected-audience=" + CartIntegrationTest.STAFF_AUDIENCE
        }
)
class CartIntegrationTest {

    static final String BUYER_ISSUER = "https://auth.mercato.test/realms/mercato-buyer";
    static final String STAFF_ISSUER = "https://auth.mercato.test/realms/mercato-staff";
    static final String BUYER_AUDIENCE = "mercato-buyer";
    static final String STAFF_AUDIENCE = "mercato-staff";
    private static final String SELLER_ID = "sel_self_operated";

    private static final KeyPair BUYER_KEY_PAIR = generateRsaKeyPair();
    private static final KeyPair STAFF_KEY_PAIR = generateRsaKeyPair();

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class EphemeralJwtDecoderConfig {

        @Bean
        @Primary
        MercatoJwtDecoderRegistry cartTestJwtDecoderRegistry(Clock clock) {
            NimbusJwtDecoder buyerDecoder = NimbusJwtDecoder
                    .withPublicKey((RSAPublicKey) BUYER_KEY_PAIR.getPublic())
                    .build();
            buyerDecoder.setJwtValidator(
                    IamSecurityConfiguration.buildTokenValidator(BUYER_ISSUER, BUYER_AUDIENCE, clock)
            );

            NimbusJwtDecoder staffDecoder = NimbusJwtDecoder
                    .withPublicKey((RSAPublicKey) STAFF_KEY_PAIR.getPublic())
                    .build();
            staffDecoder.setJwtValidator(
                    IamSecurityConfiguration.buildTokenValidator(STAFF_ISSUER, STAFF_AUDIENCE, clock)
            );

            Map<String, JwtDecoder> decoders = Map.of(
                    BUYER_ISSUER, buyerDecoder,
                    STAFF_ISSUER, staffDecoder
            );
            return issuer -> Optional.ofNullable(decoders.get(issuer));
        }
    }

    @LocalServerPort
    private int port;

    @Autowired
    private CatalogModuleApi catalog;

    @Autowired
    private InventoryModuleApi inventory;

    @Autowired
    private CartModuleApi cartApi;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper json;

    private final HttpClient http = HttpClient.newHttpClient();

    private static String sharedCategoryId;

    @BeforeAll
    static void initCategory(@Autowired CatalogModuleApi catalog) {
        Category category = catalog.createCategory(
                new NewCategory("cat_cart_" + UUID.randomUUID().toString().substring(0, 8), null, "Cart Test Electronics")
        );
        sharedCategoryId = category.categoryId();
    }

    @Test
    void authMatrix_unauthenticated401AndStaff403() throws Exception {
        String staffAdminToken = signStaffToken("staff_admin_1", List.of("ADMIN"));
        String staffOperatorToken = signStaffToken("staff_op_1", List.of("OPERATOR"));

        // Unauthenticated -> 401 UNAUTHENTICATED across all cart endpoints
        assertProblem(send("GET", "/api/v1/cart", null, null), 401, "UNAUTHENTICATED");
        assertProblem(send("POST", "/api/v1/cart/items", null, "{\"skuId\":\"sku_x\",\"quantity\":1}"), 401, "UNAUTHENTICATED");
        assertProblem(send("PUT", "/api/v1/cart/items/sku_x", null, "{\"quantity\":2}"), 401, "UNAUTHENTICATED");
        assertProblem(send("DELETE", "/api/v1/cart/items/sku_x", null, null), 401, "UNAUTHENTICATED");
        assertProblem(send("DELETE", "/api/v1/cart", null, null), 401, "UNAUTHENTICATED");

        // Staff (ADMIN & OPERATOR) -> 403 FORBIDDEN
        assertProblem(send("GET", "/api/v1/cart", staffAdminToken, null), 403, "FORBIDDEN");
        assertProblem(send("POST", "/api/v1/cart/items", staffAdminToken, "{\"skuId\":\"sku_x\",\"quantity\":1}"), 403, "FORBIDDEN");
        assertProblem(send("GET", "/api/v1/cart", staffOperatorToken, null), 403, "FORBIDDEN");
        assertProblem(send("DELETE", "/api/v1/cart/items/sku_x", staffOperatorToken, null), 403, "FORBIDDEN");
    }

    @Test
    void c1_c6_basicCrudMergeIdempotentUpdateDeleteClear() throws Exception {
        String buyerToken = signBuyerToken("buyer_c1_" + UUID.randomUUID());
        ProductSnapshot p1 = createActiveProduct("Headphones", "Black", 128_000L, 20);
        ProductSnapshot p2 = createActiveProduct("USB-C Cable", "1m", 35_000L, 50);
        String sku1 = p1.skus().getFirst().skuId();
        String sku2 = p2.skus().getFirst().skuId();

        // Empty cart
        HttpResponse<String> emptyResp = send("GET", "/api/v1/cart", buyerToken, null);
        assertThat(emptyResp.statusCode()).isEqualTo(200);
        JsonNode emptyBody = json.readTree(emptyResp.body());
        assertThat(emptyBody.get("items")).isEmpty();
        assertThat(emptyBody.get("totalAmountMinor").asLong()).isZero();
        assertThat(emptyBody.get("currency").asString()).isEqualTo("TWD");
        assertThat(emptyBody.get("hasWarnings").asBoolean()).isFalse();

        // Add SKU1 qty 2, then re-send POST (C6: accumulates to 4)
        HttpResponse<String> add1 = send("POST", "/api/v1/cart/items", buyerToken,
                "{\"skuId\":\"" + sku1 + "\",\"quantity\":2}");
        assertThat(add1.statusCode()).isEqualTo(200);
        HttpResponse<String> add2 = send("POST", "/api/v1/cart/items", buyerToken,
                "{\"skuId\":\"" + sku1 + "\",\"quantity\":2}");
        assertThat(add2.statusCode()).isEqualTo(200);
        assertThat(json.readTree(add2.body()).get("items").get(0).get("quantity").asInt()).isEqualTo(4);

        // Add SKU2 qty 3
        HttpResponse<String> addSku2 = send("POST", "/api/v1/cart/items", buyerToken,
                "{\"skuId\":\"" + sku2 + "\",\"quantity\":3}");
        assertThat(addSku2.statusCode()).isEqualTo(200);
        JsonNode multiCart = json.readTree(addSku2.body());
        assertThat(multiCart.get("itemCount").asInt()).isEqualTo(2);
        assertThat(multiCart.get("totalQuantity").asInt()).isEqualTo(7);
        assertThat(multiCart.get("totalAmountMinor").asLong()).isEqualTo(4 * 128_000L + 3 * 35_000L);

        // Update SKU1 quantity to 5 (idempotent on retry)
        HttpResponse<String> upd1 = send("PUT", "/api/v1/cart/items/" + sku1, buyerToken, "{\"quantity\":5}");
        HttpResponse<String> upd2 = send("PUT", "/api/v1/cart/items/" + sku1, buyerToken, "{\"quantity\":5}");
        assertThat(upd1.statusCode()).isEqualTo(200);
        assertThat(upd2.statusCode()).isEqualTo(200);
        assertThat(json.readTree(upd2.body()).get("totalAmountMinor").asLong())
                .isEqualTo(5 * 128_000L + 3 * 35_000L);

        // Remove SKU1 (idempotent on retry)
        HttpResponse<String> del1 = send("DELETE", "/api/v1/cart/items/" + sku1, buyerToken, null);
        HttpResponse<String> del2 = send("DELETE", "/api/v1/cart/items/" + sku1, buyerToken, null);
        assertThat(del1.statusCode()).isEqualTo(200);
        assertThat(del2.statusCode()).isEqualTo(200);
        JsonNode afterDel = json.readTree(del2.body());
        assertThat(afterDel.get("itemCount").asInt()).isEqualTo(1);
        assertThat(afterDel.get("items").get(0).get("skuId").asString()).isEqualTo(sku2);

        // Clear cart
        HttpResponse<String> cleared = send("DELETE", "/api/v1/cart", buyerToken, null);
        assertThat(cleared.statusCode()).isEqualTo(200);
        assertThat(json.readTree(cleared.body()).get("items")).isEmpty();
    }

    @Test
    void c3_buyerIsolationPreventsCrossBuyerAccess() throws Exception {
        String buyerA = "buyer_a_" + UUID.randomUUID();
        String buyerB = "buyer_b_" + UUID.randomUUID();
        String tokenA = signBuyerToken(buyerA);
        String tokenB = signBuyerToken(buyerB);

        String skuShared = createActiveProduct("Shared Mouse", "White", 50_000L, 30).skus().getFirst().skuId();
        String skuOnlyB = createActiveProduct("Only B Keyboard", "Blue", 80_000L, 30).skus().getFirst().skuId();

        // Buyer B adds both SKUs
        assertThat(send("POST", "/api/v1/cart/items", tokenB,
                "{\"skuId\":\"" + skuShared + "\",\"quantity\":2}").statusCode()).isEqualTo(200);
        HttpResponse<String> bCartResp = send("POST", "/api/v1/cart/items", tokenB,
                "{\"skuId\":\"" + skuOnlyB + "\",\"quantity\":4}");
        assertThat(bCartResp.statusCode()).isEqualTo(200);
        String buyerBCartId = json.readTree(bCartResp.body()).get("cartId").asString();

        // Buyer A adds shared SKU with untrusted buyerId field in body -> ignored, applies to A only
        HttpResponse<String> aAdd = send("POST", "/api/v1/cart/items", tokenA,
                "{\"skuId\":\"" + skuShared + "\",\"quantity\":1,\"buyerId\":\"" + buyerB + "\"}");
        assertThat(aAdd.statusCode()).isEqualTo(200);
        JsonNode aCart = json.readTree(aAdd.body());
        assertThat(aCart.get("buyerId").asString()).isEqualTo(buyerA);
        assertThat(aCart.get("itemCount").asInt()).isEqualTo(1);
        assertThat(aCart.get("items").get(0).get("quantity").asInt()).isEqualTo(1);

        // Buyer A tries to mutate Buyer B's SKU -> 404 NOT_FOUND
        assertProblem(send("PUT", "/api/v1/cart/items/" + skuOnlyB, tokenA, "{\"quantity\":1}"), 404, "NOT_FOUND");

        // Buyer A tries to reference Buyer B's cartId in path -> 404 NOT_FOUND
        assertProblem(send("GET", "/api/v1/cart/" + buyerBCartId, tokenA, null), 404, "NOT_FOUND");

        // Buyer B's cart is completely unaffected
        JsonNode bCartAfter = json.readTree(send("GET", "/api/v1/cart", tokenB, null).body());
        assertThat(bCartAfter.get("itemCount").asInt()).isEqualTo(2);
        assertThat(bCartAfter.get("totalQuantity").asInt()).isEqualTo(6);
    }

    @Test
    void c7_inputValidationAndCartLimits() throws Exception {
        String buyerToken = signBuyerToken("buyer_c7_" + UUID.randomUUID());
        String sku = createActiveProduct("Limit Test Item", "Default", 10_000L, 200).skus().getFirst().skuId();

        // Single-input violations -> 400 INVALID_REQUEST
        assertProblem(send("POST", "/api/v1/cart/items", buyerToken, "{\"skuId\":\"" + sku + "\",\"quantity\":0}"), 400, "INVALID_REQUEST");
        assertProblem(send("POST", "/api/v1/cart/items", buyerToken, "{\"skuId\":\"" + sku + "\",\"quantity\":-5}"), 400, "INVALID_REQUEST");
        assertProblem(send("POST", "/api/v1/cart/items", buyerToken, "{\"skuId\":\"" + sku + "\",\"quantity\":100}"), 400, "INVALID_REQUEST");
        assertProblem(send("POST", "/api/v1/cart/items", buyerToken, "{\"skuId\":\"" + sku + "\"}"), 400, "INVALID_REQUEST");
        assertProblem(send("POST", "/api/v1/cart/items", buyerToken, "{malformed json"), 400, "INVALID_REQUEST");

        // Cart remains empty
        assertThat(json.readTree(send("GET", "/api/v1/cart", buyerToken, null).body()).get("items")).isEmpty();

        // Add 60 then add 50 -> 409 CART_LIMIT_EXCEEDED, cart stays 60
        assertThat(send("POST", "/api/v1/cart/items", buyerToken,
                "{\"skuId\":\"" + sku + "\",\"quantity\":60}").statusCode()).isEqualTo(200);
        assertProblem(send("POST", "/api/v1/cart/items", buyerToken,
                "{\"skuId\":\"" + sku + "\",\"quantity\":50}"), 409, "CART_LIMIT_EXCEEDED");
        assertThat(json.readTree(send("GET", "/api/v1/cart", buyerToken, null).body())
                .get("items").get(0).get("quantity").asInt()).isEqualTo(60);

        // Update to 99 succeeds; update to 0 or 100 -> 400 INVALID_REQUEST
        assertThat(send("PUT", "/api/v1/cart/items/" + sku, buyerToken, "{\"quantity\":99}").statusCode()).isEqualTo(200);
        assertProblem(send("PUT", "/api/v1/cart/items/" + sku, buyerToken, "{\"quantity\":0}"), 400, "INVALID_REQUEST");
        assertProblem(send("PUT", "/api/v1/cart/items/" + sku, buyerToken, "{\"quantity\":100}"), 400, "INVALID_REQUEST");
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void malformedSkuIdReturns400WithoutErrorLog(CapturedOutput output) throws Exception {
        String buyerToken = signBuyerToken("buyer_bad_sku_" + UUID.randomUUID());
        String tooLong = "s".repeat(65);

        // "\\u0000" is sent as a JSON escape, so the parsed skuId contains a real NUL character
        for (String skuId : List.of("sku\\u0000bad", "sku/bad", "sku bad", tooLong)) {
            assertProblem(send("POST", "/api/v1/cart/items", buyerToken,
                    "{\"skuId\":\"" + skuId + "\",\"quantity\":1}"), 400, "INVALID_REQUEST");
        }
        for (String pathSkuId : List.of("sku%20bad", tooLong)) {
            String path = "/api/v1/cart/items/" + pathSkuId;
            assertProblem(send("PUT", path, buyerToken, "{\"quantity\":1}"), 400, "INVALID_REQUEST");
            assertProblem(send("DELETE", path, buyerToken, null), 400, "INVALID_REQUEST");
        }

        assertThat(output.getAll()).doesNotContain("Unhandled exception for", " ERROR ", "\"ERROR\"");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.5", "1.0", "1e0", "\"1\"", "true", "null", "[1]", "{}", "2147483648", "9999999999999"})
    void nonIntegerQuantityReturns400AndLeavesCartUnchanged(String quantity) throws Exception {
        String buyerToken = signBuyerToken("buyer_bad_qty_" + UUID.randomUUID());
        String sku = createActiveProduct("Strict Quantity Item", "Default", 10_000L, 20).skus().getFirst().skuId();
        assertThat(send("POST", "/api/v1/cart/items", buyerToken,
                "{\"skuId\":\"" + sku + "\",\"quantity\":3}").statusCode()).isEqualTo(200);

        assertProblem(send("POST", "/api/v1/cart/items", buyerToken,
                "{\"skuId\":\"" + sku + "\",\"quantity\":" + quantity + "}"), 400, "INVALID_REQUEST");
        assertProblem(send("PUT", "/api/v1/cart/items/" + sku, buyerToken,
                "{\"quantity\":" + quantity + "}"), 400, "INVALID_REQUEST");

        JsonNode cart = json.readTree(send("GET", "/api/v1/cart", buyerToken, null).body());
        assertThat(findItem(cart, sku).get("quantity").asInt()).isEqualTo(3);
    }

    @Test
    void amountOverflowIsCappedAndCartStaysUsable() throws Exception {
        String buyerToken = signBuyerToken("buyer_overflow_" + UUID.randomUUID());
        long maxPrice = Long.MAX_VALUE / 100 * 100;
        String sku1 = createActiveProduct("Priceless Vase", "Blue", maxPrice, 20).skus().getFirst().skuId();
        String sku2 = createActiveProduct("Priceless Bowl", "Green", 10_000L, 20).skus().getFirst().skuId();
        String itemPath = "/api/v1/cart/items/" + sku1;

        // Line total overflows on add and on update
        assertCartTotal(send("POST", "/api/v1/cart/items", buyerToken,
                "{\"skuId\":\"" + sku1 + "\",\"quantity\":2}"), Long.MAX_VALUE);
        assertCartTotal(send("PUT", itemPath, buyerToken, "{\"quantity\":3}"), Long.MAX_VALUE);
        assertCartTotal(send("PUT", itemPath, buyerToken, "{\"quantity\":1}"), maxPrice);

        // Sum of lines overflows, including after a price rise the buyer did not cause
        assertCartTotal(send("POST", "/api/v1/cart/items", buyerToken,
                "{\"skuId\":\"" + sku2 + "\",\"quantity\":1}"), Long.MAX_VALUE);
        catalog.changePrice(sku2, Money.twd(maxPrice));
        assertCartTotal(send("GET", "/api/v1/cart", buyerToken, null), Long.MAX_VALUE);

        assertCartTotal(send("DELETE", itemPath, buyerToken, null), maxPrice);
    }

    private void assertCartTotal(HttpResponse<String> response, long expectedTotalMinor) {
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(json.readTree(response.body()).get("totalAmountMinor").asLong()).isEqualTo(expectedTotalMinor);
    }

    @Test
    void c8_unavailableSkusRejectedWhileOutOfStockCanBeAddedAndFlagged() throws Exception {
        String buyerToken = signBuyerToken("buyer_c8_" + UUID.randomUUID());

        // Draft product
        ProductSnapshot draft = catalog.createProduct(new NewProduct(
                newId("prd"), sharedCategoryId, "Draft Lamp", "Not listed",
                List.of(new NewSku(newId("sku"), SELLER_ID, "Warm", Money.twd(50_000L)))
        ));
        String draftSku = draft.skus().getFirst().skuId();

        // Delisted product
        ProductSnapshot delistedProduct = createActiveProduct("Delisted Mug", "White", 20_000L, 10);
        String delistedProductSku = delistedProduct.skus().getFirst().skuId();
        catalog.changeStatus(delistedProduct.productId(), ProductStatus.INACTIVE);

        // Active product with one delisted SKU
        ProductSnapshot activeWithDelistedSku = catalog.createProduct(new NewProduct(
                newId("prd"), sharedCategoryId, "Multi-SKU Shirt", "Cotton",
                List.of(
                        new NewSku(newId("sku"), SELLER_ID, "M", Money.twd(60_000L)),
                        new NewSku(newId("sku"), SELLER_ID, "L", Money.twd(60_000L))
                )
        ));
        catalog.changeStatus(activeWithDelistedSku.productId(), ProductStatus.ACTIVE);
        String delistedSku = activeWithDelistedSku.skus().getFirst().skuId();
        catalog.changeSkuStatus(delistedSku, SkuStatus.INACTIVE);

        // All unavailable / unknown SKUs rejected with 409 ITEM_UNAVAILABLE
        assertProblem(send("POST", "/api/v1/cart/items", buyerToken, "{\"skuId\":\"" + draftSku + "\",\"quantity\":1}"), 409, "ITEM_UNAVAILABLE");
        assertProblem(send("POST", "/api/v1/cart/items", buyerToken, "{\"skuId\":\"" + delistedProductSku + "\",\"quantity\":1}"), 409, "ITEM_UNAVAILABLE");
        assertProblem(send("POST", "/api/v1/cart/items", buyerToken, "{\"skuId\":\"" + delistedSku + "\",\"quantity\":1}"), 409, "ITEM_UNAVAILABLE");
        assertProblem(send("POST", "/api/v1/cart/items", buyerToken, "{\"skuId\":\"sku_does_not_exist\",\"quantity\":1}"), 409, "ITEM_UNAVAILABLE");
        assertThat(json.readTree(send("GET", "/api/v1/cart", buyerToken, null).body()).get("items")).isEmpty();

        // Out-of-stock (0 stock) and insufficient-stock (stock 2, qty 5) CAN be added and are flagged
        String oosSku = createActiveProduct("OOS Speaker", "Mini", 99_000L, 0).skus().getFirst().skuId();
        String lowSku = createActiveProduct("Low Stock Fan", "Desk", 45_000L, 2).skus().getFirst().skuId();

        HttpResponse<String> addOos = send("POST", "/api/v1/cart/items", buyerToken,
                "{\"skuId\":\"" + oosSku + "\",\"quantity\":1}");
        assertThat(addOos.statusCode()).isEqualTo(200);
        JsonNode oosItem = json.readTree(addOos.body()).get("items").get(0);
        assertThat(oosItem.get("outOfStock").asBoolean()).isTrue();
        assertThat(oosItem.get("insufficientStock").asBoolean()).isTrue();
        assertThat(warningsOf(oosItem)).containsExactly("OUT_OF_STOCK");

        HttpResponse<String> addLow = send("POST", "/api/v1/cart/items", buyerToken,
                "{\"skuId\":\"" + lowSku + "\",\"quantity\":5}");
        assertThat(addLow.statusCode()).isEqualTo(200);
        JsonNode lowItem = findItem(json.readTree(addLow.body()), lowSku);
        assertThat(lowItem.get("outOfStock").asBoolean()).isFalse();
        assertThat(lowItem.get("insufficientStock").asBoolean()).isTrue();
        assertThat(lowItem.get("availableQty").asInt()).isEqualTo(2);
        assertThat(warningsOf(lowItem)).containsExactly("INSUFFICIENT_STOCK");
    }

    @Test
    void c9_c10_c11_priceStockDelistDriftCoexistAndNeverTouchInventory() throws Exception {
        String buyerToken = signBuyerToken("buyer_c9_" + UUID.randomUUID());
        ProductSnapshot product = createActiveProduct("Smart Watch", "42mm", 300_000L, 10);
        String skuId = product.skus().getFirst().skuId();

        // Add 3 units at 300_000
        assertThat(send("POST", "/api/v1/cart/items", buyerToken,
                "{\"skuId\":\"" + skuId + "\",\"quantity\":3}").statusCode()).isEqualTo(200);

        // C9: Price rises to 350_000 -> flagged
        catalog.changePrice(skuId, Money.twd(350_000L));
        JsonNode risen = findItem(json.readTree(send("GET", "/api/v1/cart", buyerToken, null).body()), skuId);
        assertThat(risen.get("priceChanged").asBoolean()).isTrue();
        assertThat(risen.get("addedPriceMinor").asLong()).isEqualTo(300_000L);
        assertThat(risen.get("currentPriceMinor").asLong()).isEqualTo(350_000L);
        assertThat(risen.get("lineTotalMinor").asLong()).isEqualTo(3 * 350_000L);
        assertThat(warningsOf(risen)).containsExactly("PRICE_CHANGED");

        // C9: Updating quantity or viewing does NOT clear priceChanged
        assertThat(send("PUT", "/api/v1/cart/items/" + skuId, buyerToken, "{\"quantity\":4}").statusCode()).isEqualTo(200);
        JsonNode afterPut = findItem(json.readTree(send("GET", "/api/v1/cart", buyerToken, null).body()), skuId);
        assertThat(afterPut.get("quantity").asInt()).isEqualTo(4);
        assertThat(afterPut.get("priceChanged").asBoolean()).isTrue();

        // C9: Price drops to 280_000 -> still flagged
        catalog.changePrice(skuId, Money.twd(280_000L));
        JsonNode dropped = findItem(json.readTree(send("GET", "/api/v1/cart", buyerToken, null).body()), skuId);
        assertThat(dropped.get("priceChanged").asBoolean()).isTrue();
        assertThat(dropped.get("currentPriceMinor").asLong()).isEqualTo(280_000L);

        // C9: Price returns to original 300_000 -> priceChanged clears!
        catalog.changePrice(skuId, Money.twd(300_000L));
        JsonNode reverted = findItem(json.readTree(send("GET", "/api/v1/cart", buyerToken, null).body()), skuId);
        assertThat(reverted.get("priceChanged").asBoolean()).isFalse();
        assertThat(warningsOf(reverted)).isEmpty();

        // C9: Price changes to 320_000, then re-adding same SKU resets baseline -> priceChanged clears!
        catalog.changePrice(skuId, Money.twd(320_000L));
        assertThat(send("POST", "/api/v1/cart/items", buyerToken,
                "{\"skuId\":\"" + skuId + "\",\"quantity\":1}").statusCode()).isEqualTo(200);
        JsonNode afterReadd = findItem(json.readTree(send("GET", "/api/v1/cart", buyerToken, null).body()), skuId);
        assertThat(afterReadd.get("quantity").asInt()).isEqualTo(5);
        assertThat(afterReadd.get("addedPriceMinor").asLong()).isEqualTo(320_000L);
        assertThat(afterReadd.get("priceChanged").asBoolean()).isFalse();

        // C10: Simultaneous price change + out of stock + delisted -> all 3 flags coexist, qty unchanged
        catalog.changePrice(skuId, Money.twd(390_000L));
        assertThat(inventory.adjustStock(new StockAdjustment("adj_drain_" + UUID.randomUUID(), SELLER_ID, skuId, -10, "drain")))
                .isEqualTo(AdjustmentOutcome.APPLIED);
        catalog.changeStatus(product.productId(), ProductStatus.INACTIVE);

        JsonNode allThree = findItem(json.readTree(send("GET", "/api/v1/cart", buyerToken, null).body()), skuId);
        assertThat(allThree.get("quantity").asInt()).isEqualTo(5);
        assertThat(allThree.get("priceChanged").asBoolean()).isTrue();
        assertThat(allThree.get("outOfStock").asBoolean()).isTrue();
        assertThat(allThree.get("insufficientStock").asBoolean()).isTrue();
        assertThat(allThree.get("unavailable").asBoolean()).isTrue();
        assertThat(warningsOf(allThree)).containsExactlyInAnyOrder("PRICE_CHANGED", "OUT_OF_STOCK", "ITEM_UNAVAILABLE");

        // C10: Restock & relist -> stock and unavailable warnings clear
        assertThat(inventory.adjustStock(new StockAdjustment("adj_refill_" + UUID.randomUUID(), SELLER_ID, skuId, 10, "refill")))
                .isEqualTo(AdjustmentOutcome.APPLIED);
        catalog.changeStatus(product.productId(), ProductStatus.ACTIVE);
        JsonNode recovered = findItem(json.readTree(send("GET", "/api/v1/cart", buyerToken, null).body()), skuId);
        assertThat(recovered.get("outOfStock").asBoolean()).isFalse();
        assertThat(recovered.get("insufficientStock").asBoolean()).isFalse();
        assertThat(recovered.get("unavailable").asBoolean()).isFalse();
        assertThat(warningsOf(recovered)).containsExactly("PRICE_CHANGED");

        // C11: Cart never reserves inventory or creates reservation rows
        assertThat(inventory.findStock(skuId)).contains(new StockLevel(skuId, SELLER_ID, 10, 0));
        Integer reservationCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM mercato_inventory.reservation_line WHERE sku_id = ?",
                Integer.class, skuId);
        assertThat(reservationCount).isZero();
    }

    @Test
    void c2_c4_concurrentHttpAddsOverRealPortAndN4Deduction() throws Exception {
        String buyerId = "buyer_http_conc_" + UUID.randomUUID();
        String buyerToken = signBuyerToken(buyerId);
        String sku1 = createActiveProduct("Concurrent Mug", "Red", 25_000L, 100).skus().getFirst().skuId();
        String sku2 = createActiveProduct("Bonus Coaster", "Cork", 5_000L, 100).skus().getFirst().skuId();

        CyclicBarrier barrier = new CyclicBarrier(20);
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> futures = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                Callable<Integer> task = () -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    return send("POST", "/api/v1/cart/items", buyerToken,
                            "{\"skuId\":\"" + sku1 + "\",\"quantity\":1}").statusCode();
                };
                futures.add(executor.submit(task));
            }
            for (Future<Integer> future : futures) {
                assertThat(future.get(60, TimeUnit.SECONDS)).isEqualTo(200);
            }
        }

        // Also add sku2
        assertThat(send("POST", "/api/v1/cart/items", buyerToken,
                "{\"skuId\":\"" + sku2 + "\",\"quantity\":3}").statusCode()).isEqualTo(200);

        // Deduct 7 of sku1 via public CartModuleApi (N4: leaves 13 of sku1 and 3 of sku2 intact)
        cartApi.deductItems(buyerId, List.of(new CartDeductionLine(sku1, 7)));

        JsonNode afterDeduct = json.readTree(send("GET", "/api/v1/cart", buyerToken, null).body());
        assertThat(findItem(afterDeduct, sku1).get("quantity").asInt()).isEqualTo(13);
        assertThat(findItem(afterDeduct, sku2).get("quantity").asInt()).isEqualTo(3);
    }

    private ProductSnapshot createActiveProduct(String title, String specName, long priceMinor, int stockQty) {
        ProductSnapshot created = catalog.createProduct(new NewProduct(
                newId("prd"), sharedCategoryId, title, title + " description",
                List.of(new NewSku(newId("sku"), SELLER_ID, specName, Money.twd(priceMinor)))
        ));
        ProductSnapshot active = catalog.changeStatus(created.productId(), ProductStatus.ACTIVE);
        if (stockQty > 0) {
            String skuId = active.skus().getFirst().skuId();
            assertThat(inventory.adjustStock(
                    new StockAdjustment("adj_" + UUID.randomUUID(), SELLER_ID, skuId, stockQty, "init")
            )).isEqualTo(AdjustmentOutcome.APPLIED);
        }
        return active;
    }

    private static String newId(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    private HttpResponse<String> send(String method, String path, String bearerToken, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + path))
                .header("Accept", "application/json");
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(body));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void assertProblem(HttpResponse<String> response, int expectedStatus, String expectedCode) throws Exception {
        assertThat(response.statusCode()).isEqualTo(expectedStatus);
        assertThat(response.headers().firstValue("Content-Type").orElse(""))
                .contains("application/problem+json");
        JsonNode node = json.readTree(response.body());
        assertThat(node.get("code").asString()).isEqualTo(expectedCode);
        assertThat(node.get("correlationId").asString()).isNotBlank();
    }

    private static JsonNode findItem(JsonNode cartNode, String skuId) {
        for (JsonNode item : cartNode.get("items")) {
            if (skuId.equals(item.get("skuId").asString())) {
                return item;
            }
        }
        throw new AssertionError("SKU not found in cart: " + skuId);
    }

    private static List<String> warningsOf(JsonNode itemNode) {
        List<String> result = new ArrayList<>();
        for (JsonNode w : itemNode.get("warnings")) {
            result.add(w.asString());
        }
        return result;
    }

    private static String signBuyerToken(String subject) {
        return signToken(BUYER_KEY_PAIR, BUYER_ISSUER, BUYER_AUDIENCE, subject, List.of("BUYER"));
    }

    private static String signStaffToken(String subject, List<String> roles) {
        return signToken(STAFF_KEY_PAIR, STAFF_ISSUER, STAFF_AUDIENCE, subject, roles);
    }

    private static String signToken(
            KeyPair keyPair,
            String issuer,
            String audience,
            String subject,
            List<String> roles
    ) {
        Instant now = Instant.now();
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(audience)
                .subject(subject)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .claim("realm_access", Map.of("roles", roles))
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.RS256), claims);
        try {
            jwt.sign(new RSASSASigner((RSAPrivateKey) keyPair.getPrivate()));
            return jwt.serialize();
        } catch (JOSEException ex) {
            throw new IllegalStateException("Failed to sign test JWT", ex);
        }
    }

    private static KeyPair generateRsaKeyPair() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to generate RSA key pair", ex);
        }
    }
}

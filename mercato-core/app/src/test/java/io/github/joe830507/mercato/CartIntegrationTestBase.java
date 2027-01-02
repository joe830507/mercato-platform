package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.catalog.api.NewCategory;
import io.github.joe830507.mercato.catalog.api.NewProduct;
import io.github.joe830507.mercato.catalog.api.NewSku;
import io.github.joe830507.mercato.catalog.api.ProductImage;
import io.github.joe830507.mercato.catalog.api.ProductStatus;
import io.github.joe830507.mercato.catalog.api.SkuAttribute;
import io.github.joe830507.mercato.catalog.api.SkuStatus;
import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.inventory.api.StockAdjustment;
import io.github.joe830507.mercato.libs.eventenvelope.Money;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** Buyers, SKUs and HTTP calls for the cart API tests. Every test uses its own buyer and SKUs. */
abstract class CartIntegrationTestBase {

    static final String CART = "/api/v1/cart";
    static final String ITEMS = CART + "/items";
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Container
    static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();

    @Container
    static final GenericContainer<?> REDIS = MercatoContainers.newRedisContainer();

    @DynamicPropertySource
    static void registerContainerProperties(DynamicPropertyRegistry registry) {
        MercatoContainers.registerProperties(registry, POSTGRES, REDIS);
    }

    @LocalServerPort
    int port;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ObjectMapper json;

    @Autowired
    CatalogModuleApi catalog;

    @Autowired
    InventoryModuleApi inventory;

    record Buyer(String id, String token) {
    }

    Buyer buyer() {
        String id = UUID.randomUUID().toString();
        new AccountRows(jdbc).create(id, "BUYER", "ACTIVE", "BUYER");
        return new Buyer(id, TestTokens.buyer(id, "BUYER"));
    }

    /** A listed SKU priced at {@code price}; without stock records when {@code stock} is 0. */
    String sku(long price, int stock) {
        String category = id("cat");
        catalog.createCategory(new NewCategory(category, null, category));
        String product = id("prd");
        String sku = id("sku");
        var created = catalog.createProduct(new NewProduct(product, "sel_self_operated", category, "cart test",
                "description", null,
                List.of(new ProductImage("https://img.example.com/cart.png", true)), List.of(new NewSku(sku, id("code"),
                List.of(new SkuAttribute("color", "black")), null, SkuStatus.ACTIVE, Money.twd(price)))));
        catalog.changeStatus(product, created.version(), ProductStatus.ACTIVE);
        if (stock > 0) {
            stock(sku, stock);
        }
        return sku;
    }

    void stock(String sku, int delta) {
        inventory.adjustStock(new StockAdjustment(
                id("adj"), "sel_self_operated", sku, delta, "test stock", "acc_staff", "test"));
    }

    void changePrice(String sku, long price) {
        var offer = catalog.findSkus(List.of(sku)).getFirst();
        long version = catalog.findProducts(List.of(offer.productId())).getFirst().version();
        catalog.changePrice(sku, version, Money.twd(price));
    }

    void delistProduct(String sku) {
        jdbc.update("""
                UPDATE mercato_catalog.product SET status = 'INACTIVE'
                WHERE product_id = (SELECT product_id FROM mercato_catalog.sku WHERE sku_id = ?)
                """, sku);
    }

    /** Writes a cart row directly, for states that the API cannot produce or only slowly. */
    void seed(Buyer buyer, String sku, int quantity, long price, long version) {
        Timestamp now = Timestamp.from(Instant.now());
        jdbc.update("""
                INSERT INTO mercato_cart.carts VALUES (?, ?, ?, ?) ON CONFLICT (buyer_id) DO NOTHING
                """, id("crt"), buyer.id(), now, now);
        jdbc.update("""
                INSERT INTO mercato_cart.cart_items
                SELECT cart_id, ?, ?, ?, 'TWD', ?, ?, ? FROM mercato_cart.carts WHERE buyer_id = ?
                """, sku, quantity, price, version, now, now, buyer.id());
    }

    /** Every row of the buyer's cart, to compare before and after. */
    List<Map<String, Object>> rows(Buyer buyer) {
        return jdbc.queryForList("""
                SELECT c.cart_id, c.updated_at AS cart_updated_at, i.*
                FROM mercato_cart.carts c LEFT JOIN mercato_cart.cart_items i USING (cart_id)
                WHERE c.buyer_id = ? ORDER BY i.sku_id
                """, buyer.id());
    }

    Integer quantity(Buyer buyer, String sku) {
        return jdbc.queryForList("""
                SELECT i.quantity FROM mercato_cart.cart_items i JOIN mercato_cart.carts c USING (cart_id)
                WHERE c.buyer_id = ? AND i.sku_id = ?
                """, Integer.class, buyer.id(), sku).stream().findFirst().orElse(null);
    }

    HttpResponse<String> send(String method, String path, String token, String body) {
        try {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                    .header("Content-Type", "application/json")
                    .method(method, body == null
                            ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
            if (token != null) {
                request.header("Authorization", "Bearer " + token);
            }
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    HttpResponse<String> add(Buyer buyer, String sku, int quantity) {
        return send("POST", ITEMS, buyer.token(), "{\"skuId\":\"" + sku + "\",\"quantity\":" + quantity + "}");
    }

    HttpResponse<String> put(Buyer buyer, String sku, int quantity) {
        return send("PUT", ITEMS + "/" + sku, buyer.token(), "{\"quantity\":" + quantity + "}");
    }

    HttpResponse<String> view(Buyer buyer) {
        return send("GET", CART, buyer.token(), null);
    }

    JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return json.readTree(response.body());
    }

    JsonNode problem(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.headers().firstValue("Content-Type").orElse("")).startsWith("application/problem+json");
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        JsonNode body = json.readTree(response.body());
        assertThat(body.get("code").asString()).isEqualTo(code);
        assertThat(body.get("correlationId").asString()).isNotBlank();
        return body;
    }

    static String id(String prefix) {
        return prefix + "_" + UUID.randomUUID();
    }
}

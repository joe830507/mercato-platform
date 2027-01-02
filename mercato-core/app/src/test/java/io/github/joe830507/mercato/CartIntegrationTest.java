package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.github.joe830507.mercato.catalog.api.CatalogModuleApi;
import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Testcontainers;
import tools.jackson.databind.JsonNode;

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
                "mercato.security.authorization-source=database"
        }
)
@Import(TestTokens.Decoders.class)
class CartIntegrationTest extends CartIntegrationTestBase {

    @MockitoSpyBean
    private CatalogModuleApi catalogSpy;

    @MockitoSpyBean
    private InventoryModuleApi inventorySpy;

    @Autowired
    private MeterRegistry meters;

    @Test
    void addChangeAndRemoveItems() {
        Buyer buyer = buyer();
        JsonNode empty = ok(view(buyer));
        assertThat(empty).isEqualTo(json.readTree("""
                {"items":[],"distinctSkuCount":0,"totalQuantity":0,"totalAmountMinor":0,"currency":"TWD",
                 "limits":{"maxDistinctSkus":50,"maxQtyPerSku":99}}
                """));
        assertThat(rows(buyer)).as("viewing creates no cart").isEmpty();

        String first = sku(100, 50);
        String second = sku(200, 50);
        ok(add(buyer, first, 2));
        ok(add(buyer, second, 1));
        HttpResponse<String> response = add(buyer, first, 3);
        JsonNode cart = ok(response);
        assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        assertThat(response.headers().firstValue("X-Correlation-Id")).isPresent();
        assertThat(cart.get("items").get(0).get("skuId").asString()).as("newest first, adding again keeps the place")
                .isEqualTo(second);
        assertThat(cart.get("items").get(1).propertyNames()).containsExactlyInAnyOrder("skuId", "productId",
                "productTitle", "specName", "attributes", "imageUrl", "quantity", "addedPriceMinor", "addedCurrency",
                "currentPriceMinor", "currentCurrency", "subtotalMinor", "warnings");
        assertThat(cart.get("items").get(1).get("quantity").asInt()).isEqualTo(5);
        assertThat(cart.get("totalQuantity").asInt()).isEqualTo(6);
        assertThat(cart.get("totalAmountMinor").asLong()).isEqualTo(700);

        assertThat(ok(put(buyer, first, 4)).get("totalAmountMinor").asLong()).isEqualTo(600);
        assertThat(ok(put(buyer, first, 4)).get("totalQuantity").asInt()).isEqualTo(5);

        for (int i = 0; i < 2; i++) {
            HttpResponse<String> removed = send("DELETE", ITEMS + "/" + first, buyer.token(), null);
            assertThat(removed.statusCode()).isEqualTo(204);
            assertThat(removed.body()).isEmpty();
            assertThat(removed.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
        }
        assertThat(ok(view(buyer)).get("distinctSkuCount").asInt()).isEqualTo(1);
        assertThat(send("DELETE", CART, buyer.token(), null).statusCode()).isEqualTo(204);
        assertThat(ok(view(buyer))).isEqualTo(empty);

        Buyer never = buyer();
        assertThat(send("DELETE", CART, never.token(), null).statusCode()).isEqualTo(204);
        assertThat(send("DELETE", ITEMS + "/x", never.token(), null).statusCode()).isEqualTo(204);
        problem(put(never, first, 200), 404, "NOT_FOUND");
        assertThat(rows(never)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0", "1e0", "1.5", "\"1\"", "true", "null", "2147483648", "-2147483649",
            "99999999999999999999", "0", "-1", "[1]", "{}"})
    void quantityMustBeAPositiveJsonInteger(String quantity) {
        Buyer buyer = buyer();
        String sku = sku(100, 5);
        ok(add(buyer, sku, 1));
        var before = rows(buyer);
        for (HttpResponse<String> response : List.of(
                send("POST", ITEMS, buyer.token(), "{\"skuId\":\"" + sku + "\",\"quantity\":" + quantity + "}"),
                send("PUT", ITEMS + "/" + sku, buyer.token(), "{\"quantity\":" + quantity + "}"))) {
            JsonNode error = problem(response, 400, "INVALID_REQUEST").get("details").get("errors").get(0);
            assertThat(error.get("field").asString()).isEqualTo("quantity");
            assertThat(error.get("code").asString()).isIn("INVALID_VALUE", "REQUIRED");
        }
        assertThat(rows(buyer)).isEqualTo(before);
    }

    @Test
    void otherInputErrorsAndExtraFields() {
        Buyer buyer = buyer();
        String sku = sku(100, 5);
        for (String body : List.of("", "null", "[]", "{", "{}", "{\"quantity\":1}", "{\"skuId\":\"\",\"quantity\":1}",
                "{\"skuId\":\"a b\",\"quantity\":1}", "{\"skuId\":\"a/b\",\"quantity\":1}",
                "{\"skuId\":5,\"quantity\":1}", "{\"skuId\":\"" + "a".repeat(65) + "\",\"quantity\":1}",
                "{\"skuId\":\"" + sku + "\"}")) {
            problem(send("POST", ITEMS, buyer.token(), body), 400, "INVALID_REQUEST");
        }
        for (String bad : List.of("sku.bad", "sku%20bad", "a".repeat(65))) {
            problem(put(buyer, bad, 1), 400, "INVALID_REQUEST");
            problem(send("DELETE", ITEMS + "/" + bad, buyer.token(), null), 400, "INVALID_REQUEST");
        }
        assertThat(rows(buyer)).isEmpty();

        Buyer other = buyer();
        JsonNode cart = ok(send("POST", ITEMS, buyer.token(), "{\"skuId\":\"" + sku + "\",\"quantity\":1,"
                + "\"buyerId\":\"" + other.id() + "\",\"cartId\":\"crt_x\",\"priceMinor\":1}"));
        assertThat(cart.get("items").get(0).get("addedPriceMinor").asLong()).isEqualTo(100);
        assertThat(rows(other)).isEmpty();
        problem(put(other, sku, 2), 404, "NOT_FOUND");
        assertThat(send("DELETE", ITEMS + "/" + sku, other.token(), null).statusCode()).isEqualTo(204);
        assertThat(quantity(buyer, sku)).isEqualTo(1);
    }

    @Test
    void onlyAnActiveBuyerWithThePermissionGetsIn() {
        Buyer suspended = buyer();
        jdbc.update("UPDATE mercato_iam.accounts SET status = 'SUSPENDED' WHERE account_id = ?", suspended.id());
        String staff = id("acc");
        new AccountRows(jdbc).create(staff, "STAFF", "ACTIVE", "SUPER_ADMIN");
        Buyer noRole = buyer();
        jdbc.update("DELETE FROM mercato_iam.account_roles WHERE account_id = ?", noRole.id());
        String body = "{\"skuId\":\"x\",\"quantity\":1.5}";
        String[][] endpoints = {{"GET", CART, null}, {"DELETE", CART, null}, {"POST", ITEMS, body},
                {"PUT", ITEMS + "/x", body}, {"DELETE", ITEMS + "/x", null}};
        for (String[] endpoint : endpoints) {
            problem(send(endpoint[0], endpoint[1], null, endpoint[2]), 401, "UNAUTHENTICATED");
            problem(send(endpoint[0], endpoint[1], TestTokens.staff(staff), endpoint[2]), 403, "FORBIDDEN");
            problem(send(endpoint[0], endpoint[1], noRole.token(), endpoint[2]), 403, "FORBIDDEN");
            problem(send(endpoint[0], endpoint[1], suspended.token(), endpoint[2]), 403, "ACCOUNT_NOT_ACTIVE");
        }
    }

    @Test
    void unbuyableItemsAreRefusedAndShortStockIsNot() {
        Buyer buyer = buyer();
        String delisted = sku(100, 5);
        delistProduct(delisted);
        String stopped = sku(100, 5);
        jdbc.update("UPDATE mercato_catalog.sku SET status = 'INACTIVE' WHERE sku_id = ?", stopped);
        double before = count("mercato_cart_rejections_total", "reason", "item_unavailable");
        for (String sku : List.of(delisted, stopped, "sku_unknown")) {
            JsonNode details = problem(add(buyer, sku, 1), 409, "ITEM_UNAVAILABLE").get("details");
            assertThat(details.get("items").get(0).get("skuId").asString()).isEqualTo(sku);
        }
        assertThat(rows(buyer)).isEmpty();
        assertThat(count("mercato_cart_rejections_total", "reason", "item_unavailable")).isEqualTo(before + 3);

        assertThat(ok(add(buyer, sku(100, 0), 2)).at("/items/0/warnings/0").asString()).isEqualTo("OUT_OF_STOCK");
        assertThat(ok(add(buyer, sku(100, 1), 2)).at("/items/0/warnings/0").asString())
                .isEqualTo("INSUFFICIENT_STOCK");
    }

    @Test
    void warningsAndTotalsCoverEveryCombination() {
        Buyer buyer = buyer();
        List<String> expected = new ArrayList<>();
        List<String> skus = new ArrayList<>();
        long total = 0;
        for (boolean available : new boolean[] {true, false}) {
            for (boolean samePrice : new boolean[] {true, false}) {
                for (int stock : new int[] {5, 1, 0}) {
                    String sku = sku(100, stock);
                    seed(buyer, sku, 3, samePrice ? 100 : 90, 1);
                    if (!available) {
                        delistProduct(sku);
                    }
                    List<String> warnings = new ArrayList<>();
                    if (!available) {
                        warnings.add("ITEM_UNAVAILABLE");
                    }
                    if (!samePrice) {
                        warnings.add("PRICE_CHANGED");
                    }
                    if (stock < 3) {
                        warnings.add(stock == 0 ? "OUT_OF_STOCK" : "INSUFFICIENT_STOCK");
                    }
                    skus.add(sku);
                    expected.add(String.join(",", warnings));
                    total += available && stock > 0 ? 300 : 0;
                }
            }
        }
        seed(buyer, "sku_missing", 3, 100, 1);

        JsonNode cart = ok(view(buyer));
        for (JsonNode item : cart.get("items")) {
            List<String> warnings = new ArrayList<>();
            item.get("warnings").forEach(warning -> warnings.add(warning.asString()));
            String sku = item.get("skuId").asString();
            if (sku.equals("sku_missing")) {
                assertThat(warnings).containsExactly("ITEM_UNAVAILABLE");
                for (String field : List.of("productId", "productTitle", "specName", "attributes", "imageUrl",
                        "currentPriceMinor", "currentCurrency", "subtotalMinor")) {
                    assertThat(item.has(field) && item.get(field).isNull()).as(field).isTrue();
                }
            } else {
                assertThat(String.join(",", warnings)).isEqualTo(expected.get(skus.indexOf(sku)));
                assertThat(item.get("subtotalMinor").asLong()).isEqualTo(300);
            }
        }
        assertThat(cart.get("distinctSkuCount").asInt()).isEqualTo(13);
        assertThat(cart.get("totalQuantity").asInt()).isEqualTo(39);
        assertThat(cart.get("totalAmountMinor").asLong()).isEqualTo(total);
        assertThat(view(buyer).body()).doesNotContain("availableQty", "cartId", "buyerId", "priceVersion");
    }

    @Test
    void damagedAmountsThatOverflowAreReportedAsUnknown() {
        Buyer buyer = buyer();
        String sku = sku(10_000_000_000L, 5);
        seed(buyer, sku, 2_000_000_000, 10_000_000_000L, 1);
        JsonNode cart = ok(view(buyer));
        assertThat(cart.get("totalAmountMinor").isNull()).isTrue();
        assertThat(cart.at("/items/0/subtotalMinor").isNull()).isTrue();
    }

    @Test
    void basePriceFollowsAddsOnlyAndNeverGoesBack() {
        Buyer buyer = buyer();
        String sku = sku(100, 50);
        ok(add(buyer, sku, 1));
        changePrice(sku, 200);
        assertThat(ok(put(buyer, sku, 2)).at("/items/0/warnings/0").asString()).isEqualTo("PRICE_CHANGED");
        assertThat(ok(add(buyer, sku, 1)).at("/items/0/warnings")).isEmpty();
        // As if a newer price had been stored than the one this request can read.
        jdbc.update("""
                UPDATE mercato_cart.cart_items SET added_price_minor = 500, added_price_version = 9
                WHERE sku_id = ?
                """, sku);
        JsonNode cart = ok(add(buyer, sku, 1));
        assertThat(cart.at("/items/0/quantity").asInt()).isEqualTo(4);
        assertThat(cart.at("/items/0/addedPriceMinor").asLong()).isEqualTo(500);
    }

    @Test
    void limits() {
        Buyer buyer = buyer();
        String sku = sku(100, 5);
        for (HttpResponse<String> response : List.of(add(buyer, sku, 100), add(buyer, "sku_unknown", 100))) {
            assertOverLimit(response);
        }
        ok(add(buyer, sku, 60));
        assertOverLimit(put(buyer, sku, 100));
        JsonNode details = problem(add(buyer, sku, 40), 409, "CART_LIMIT_EXCEEDED").get("details");
        assertThat(details).isEqualTo(json.readTree(
                "{\"limitType\":\"QTY_PER_SKU\",\"limit\":99,\"current\":60,\"skuId\":\"" + sku + "\"}"));
        ok(add(buyer, sku, 39));

        IntStream.range(0, 49).forEach(i -> seed(buyer, "sku_seed_" + i, 1, 100, 1));
        var before = rows(buyer);
        String extra = sku(100, 5);
        details = problem(add(buyer, extra, 1), 409, "CART_LIMIT_EXCEEDED").get("details");
        assertThat(details).isEqualTo(json.readTree(
                "{\"limitType\":\"DISTINCT_SKUS\",\"limit\":50,\"current\":50,\"skuId\":\"" + extra + "\"}"));
        assertThat(rows(buyer)).isEqualTo(before);
        ok(put(buyer, sku, 1));
        ok(add(buyer, sku, 98));
    }

    @Test
    void oneBatchLookupPerRequestAndNoneForDeletesOrAnEmptyCart() {
        Buyer buyer = buyer();
        IntStream.range(0, 49).forEach(i -> seed(buyer, "sku_seed_" + i, 1, 100, 1));
        String sku = sku(100, 5);
        List<Callable<?>> requests = List.of(() -> ok(add(buyer, sku, 1)), () -> ok(put(buyer, sku, 2)),
                () -> ok(view(buyer)));
        requests.forEach(request -> {
            clearInvocations(catalogSpy, inventorySpy);
            call(request);
            verify(catalogSpy, times(1)).findSkus(any());
            verify(inventorySpy, times(1)).findStocks(any());
        });
        clearInvocations(catalogSpy, inventorySpy);
        send("DELETE", ITEMS + "/" + sku, buyer.token(), null);
        send("DELETE", CART, buyer.token(), null);
        ok(view(buyer));
        verify(catalogSpy, never()).findSkus(any());
        verify(inventorySpy, never()).findStocks(any());
    }

    @Test
    void aFailedDependencyWritesNothing() {
        Buyer buyer = buyer();
        String sku = sku(100, 50);
        ok(add(buyer, sku, 1));
        var before = rows(buyer);
        for (String dependency : List.of("catalog", "inventory")) {
            if (dependency.equals("catalog")) {
                doThrow(new IllegalArgumentException("broken")).when(catalogSpy).findSkus(any());
            } else {
                doThrow(new IllegalStateException("broken")).when(inventorySpy).findStocks(any());
            }
            for (String operation : List.of("view", "add", "update")) {
                double count = dependencyFailures(dependency, operation);
                HttpResponse<String> response = switch (operation) {
                    case "view" -> view(buyer);
                    case "add" -> add(buyer, sku, 1);
                    default -> put(buyer, sku, 5);
                };
                problem(response, 503, "SERVICE_UNAVAILABLE");
                assertThat(dependencyFailures(dependency, operation)).isEqualTo(count + 1);
            }
            assertThat(send("DELETE", ITEMS + "/other", buyer.token(), null).statusCode()).isEqualTo(204);
            assertThat(rows(buyer)).isEqualTo(before);
            org.mockito.Mockito.reset(catalogSpy, inventorySpy);
        }
        ok(add(buyer, sku, 1));
        assertThat(quantity(buyer, sku)).isEqualTo(2);
    }

    @Test
    void whatAnotherDeviceAddedMeanwhileIsLookedUpUnderTheLock() {
        Buyer buyer = buyer();
        String sku = sku(100, 50);
        String other = sku(100, 50);
        ok(add(buyer, sku, 1));
        double lateLookups = count("mercato_cart_late_lookups_total");

        betweenLookupAndLock(() -> {
            ok(add(buyer, other, 1));
            changePrice(sku, 200);
            ok(add(buyer, sku, 1));
        });
        JsonNode cart = ok(add(buyer, sku, 1));

        assertThat(cart.get("distinctSkuCount").asInt()).isEqualTo(2);
        cart.get("items").forEach(item -> assertThat(item.get("warnings")).isEmpty());
        assertThat(quantity(buyer, sku)).isEqualTo(3);
        assertThat(count("mercato_cart_late_lookups_total")).isEqualTo(lateLookups + 1);
    }

    @Test
    void aFailedLateLookupOrAnItemGoneUnbuyableRollsBack() {
        Buyer buyer = buyer();
        String sku = sku(100, 50);
        ok(add(buyer, sku, 1));
        String added = sku(100, 50);
        AtomicInteger calls = betweenLookupAndLock(() -> ok(add(buyer, added, 1)), 3);
        problem(add(buyer, sku, 1), 503, "SERVICE_UNAVAILABLE");
        assertThat(calls.get()).isEqualTo(3);
        assertThat(quantity(buyer, sku)).isEqualTo(1);

        betweenLookupAndLock(() -> {
            changePrice(sku, 200);
            ok(add(buyer, sku, 1));
            delistProduct(sku);
        });
        problem(add(buyer, sku, 1), 409, "ITEM_UNAVAILABLE");
        assertThat(quantity(buyer, sku)).isEqualTo(2);
    }

    @Test
    void anItemRemovedMeanwhileIsNotPutBack() {
        Buyer buyer = buyer();
        String sku = sku(100, 50);
        ok(add(buyer, sku, 1));
        betweenLookupAndLock(() -> send("DELETE", ITEMS + "/" + sku, buyer.token(), null));
        problem(put(buyer, sku, 2), 404, "NOT_FOUND");
        assertThat(quantity(buyer, sku)).isNull();
    }

    @Test
    void lockTimeoutsAnswer503AndWriteNothing() throws Exception {
        Buyer buyer = buyer();
        String sku = sku(100, 50);
        ok(add(buyer, sku, 1));
        var before = rows(buyer);
        double adds = count("mercato_cart_lock_timeouts_total", "operation", "add");
        double clears = count("mercato_cart_lock_timeouts_total", "operation", "clear");
        try (Connection connection = jdbc.getDataSource().getConnection();
             var lock = connection.prepareStatement(
                     "SELECT * FROM mercato_cart.carts WHERE buyer_id = ? FOR UPDATE")) {
            connection.setAutoCommit(false);
            lock.setString(1, buyer.id());
            lock.execute();
            ok(view(buyer));
            problem(add(buyer, sku, 1), 503, "SERVICE_UNAVAILABLE");
            problem(send("DELETE", CART, buyer.token(), null), 503, "SERVICE_UNAVAILABLE");
            connection.rollback();
        }
        assertThat(rows(buyer)).isEqualTo(before);
        assertThat(count("mercato_cart_lock_timeouts_total", "operation", "add")).isEqualTo(adds + 1);
        assertThat(count("mercato_cart_lock_timeouts_total", "operation", "clear")).isEqualTo(clears + 1);

        // A first add waits for whoever is creating the same buyer's cart.
        Buyer newcomer = buyer();
        try (Connection connection = jdbc.getDataSource().getConnection();
             var insert = connection.prepareStatement(
                     "INSERT INTO mercato_cart.carts VALUES ('crt_held', ?, now(), now())")) {
            connection.setAutoCommit(false);
            insert.setString(1, newcomer.id());
            insert.execute();
            problem(add(newcomer, sku, 1), 503, "SERVICE_UNAVAILABLE");
            connection.rollback();
        }
        assertThat(rows(newcomer)).isEmpty();
        ok(add(newcomer, sku, 1));
    }

    @Test
    void aSlowStatementIs503ButAFailedCommitIs500() {
        Buyer buyer = buyer();
        String sku = sku(100, 50);
        ok(add(buyer, sku, 1));
        var before = rows(buyer);
        jdbc.execute("""
                CREATE FUNCTION mercato_cart.slow() RETURNS trigger LANGUAGE plpgsql
                AS 'BEGIN PERFORM pg_sleep(6); RETURN NEW; END'
                """);
        jdbc.execute("""
                CREATE FUNCTION mercato_cart.refuse() RETURNS trigger LANGUAGE plpgsql
                AS 'BEGIN RAISE EXCEPTION ''commit refused''; END'
                """);
        try {
            jdbc.execute("""
                    CREATE TRIGGER slow BEFORE UPDATE ON mercato_cart.cart_items
                    FOR EACH ROW EXECUTE FUNCTION mercato_cart.slow()
                    """);
            problem(add(buyer, sku, 1), 503, "SERVICE_UNAVAILABLE");
            jdbc.execute("DROP TRIGGER slow ON mercato_cart.cart_items");
            // Deferred, so that it fails in COMMIT itself.
            jdbc.execute("""
                    CREATE CONSTRAINT TRIGGER refuse AFTER UPDATE ON mercato_cart.cart_items
                    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION mercato_cart.refuse()
                    """);
            problem(add(buyer, sku, 1), 500, "INTERNAL_ERROR");
        } finally {
            jdbc.execute("DROP FUNCTION mercato_cart.slow() CASCADE");
            jdbc.execute("DROP FUNCTION mercato_cart.refuse() CASCADE");
        }
        assertThat(rows(buyer)).isEqualTo(before);
    }

    @Test
    void concurrentAddsLoseNothingAndKeepTheLimits() throws Exception {
        String sku = sku(100, 50);
        Buyer first = buyer();
        assertThat(together(20, i -> add(first, sku, 1))).containsOnly(200);
        assertThat(quantity(first, sku)).isEqualTo(20);

        Buyer nearlyFull = buyer();
        seed(nearlyFull, sku, 90, 100, 1);
        assertThat(together(10, i -> add(nearlyFull, sku, 5)).stream().filter(status -> status == 200)).hasSize(1);
        assertThat(quantity(nearlyFull, sku)).isEqualTo(95);

        Buyer oneLeft = buyer();
        IntStream.range(0, 49).forEach(i -> seed(oneLeft, "sku_seed_" + i, 1, 100, 1));
        List<String> skus = IntStream.range(0, 6).mapToObj(i -> sku(100, 5)).toList();
        List<Integer> statuses = together(6, i -> add(oneLeft, skus.get(i), 1));
        assertThat(statuses.stream().filter(status -> status == 200)).hasSize(1);
        assertThat(statuses.stream().filter(status -> status == 409)).hasSize(5);
        assertThat(rows(oneLeft)).hasSize(50);
    }

    @Test
    void countersStartAtZero() {
        Map.of("mercato_cart_rejections_total", 3, "mercato_cart_dependency_failures_total", 6,
                "mercato_cart_lock_timeouts_total", 5, "mercato_cart_late_lookups_total", 1,
                "mercato_cart_deductions_total", 2, "mercato_cart_deduction_failures_total", 2)
                .forEach((name, series) -> assertThat(meters.find(name).counters()).as(name).hasSize(series));
    }

    private void assertOverLimit(HttpResponse<String> response) {
        JsonNode errors = problem(response, 400, "INVALID_REQUEST").get("details").get("errors");
        assertThat(errors).hasSize(1);
        assertThat(errors.get(0).get("field").asString()).isEqualTo("quantity");
        assertThat(errors.get(0).get("code").asString()).isEqualTo("LIMIT_EXCEEDED");
    }

    private void betweenLookupAndLock(Runnable otherDevice) {
        betweenLookupAndLock(otherDevice, 0);
    }

    /**
     * Runs {@code otherDevice} right after the next stock lookup, which is the one before the lock.
     *
     * @param failingCall the number of the stock lookup that fails, counting those of the other device; 0 for none
     */
    private AtomicInteger betweenLookupAndLock(Runnable otherDevice, int failingCall) {
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            int call = calls.incrementAndGet();
            if (call == failingCall) {
                throw new IllegalStateException("broken");
            }
            Object result = invocation.callRealMethod();
            if (call == 1) {
                // On a thread of its own, so that it does not join the request's read-only transaction.
                CompletableFuture.runAsync(otherDevice).join();
            }
            return result;
        }).when(inventorySpy).findStocks(any());
        return calls;
    }

    private List<Integer> together(int count, java.util.function.IntFunction<HttpResponse<String>> request)
            throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Integer>> results = IntStream.range(0, count)
                    .mapToObj(i -> executor.submit(() -> request.apply(i).statusCode()))
                    .toList();
            List<Integer> statuses = new ArrayList<>();
            for (Future<Integer> result : results) {
                statuses.add(result.get());
            }
            return statuses;
        }
    }

    private static void call(Callable<?> request) {
        try {
            request.call();
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private double dependencyFailures(String dependency, String operation) {
        return meters.get("mercato_cart_dependency_failures_total")
                .tags("dependency", dependency, "operation", operation).counter().count();
    }

    private double count(String name, String... tags) {
        return meters.get(name).tags(tags).counter().count();
    }
}

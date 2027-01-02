package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.inventory.api.ReservationStatus;
import io.github.joe830507.mercato.inventory.api.ReserveResult;
import io.github.joe830507.mercato.libs.outbox.OutboxRelay;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        // Give this class its own Spring context. The inherited containers restart on new ports
        // between test classes and CartDeductionIntegrationTest's cached pool is then stale.
        "spring.application.name=mercato-checkout-test",
        "mercato.outbox.relay-scheduling-enabled=false",
        "management.otlp.metrics.export.enabled=false",
        "management.tracing.export.otlp.enabled=false",
        "management.logging.export.otlp.enabled=false",
        "mercato.security.buyer.issuer-uri=" + TestTokens.BUYER_ISSUER,
        "mercato.security.staff.issuer-uri=" + TestTokens.STAFF_ISSUER,
        "mercato.security.authorization-source=database"
})
@Import(TestTokens.Decoders.class)
class CheckoutIntegrationTest extends CartIntegrationTestBase {
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final String PATH = "/api/v1/checkouts";

    String body(String... ids) {
        return """
                {"buyerId":"ignored","totalAmountMinor":1,"items":[%s],
                 "recipient":{"name":" PrivateBuyer ","phone":"＋８８６ ９１２-３４５-６７８","address":" PrivateStreet "}}
                """.formatted(Arrays.stream(ids).map(id -> """
                {"skuId":"%s","quantity":1,"expectedPriceMinor":100,"expectedPriceVersion":99}
                """.formatted(id)).collect(Collectors.joining(",")));
    }

    HttpResponse<String> post(Buyer buyer, String key, String body) {
        return postWithToken(buyer.token(), key, body);
    }

    HttpResponse<String> postWithToken(String token, String key, String body) {
        try {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + PATH))
                    .timeout(Duration.ofSeconds(20)).header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token).header("Idempotency-Key", key)
                    .POST(HttpRequest.BodyPublishers.ofString(body));
            return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void rejectsStaffAndBuyerWithoutCheckoutPermissionWith403AndNoRequestRow() {
        String sku = sku(100, 2);
        String purchase = body(sku);

        String staffId = UUID.randomUUID().toString();
        new AccountRows(jdbc).create(staffId, "STAFF", "ACTIVE", "OPS_ADMIN");
        String staffToken = TestTokens.staff(staffId, "OPS_ADMIN");
        problem(postWithToken(staffToken, "staff-key", purchase), 403, "FORBIDDEN");

        String buyerWithoutPermissionId = UUID.randomUUID().toString();
        new AccountRows(jdbc).create(buyerWithoutPermissionId, "BUYER", "ACTIVE");
        String buyerWithoutPermissionToken = TestTokens.buyer(buyerWithoutPermissionId, "BUYER");
        problem(postWithToken(buyerWithoutPermissionToken, "no-perm-key", purchase), 403, "FORBIDDEN");

        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM mercato_ordering.checkout_requests WHERE buyer_id IN (?, ?)
                """, Integer.class, staffId, buyerWithoutPermissionId)).isZero();
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void privateSnapshotAndCartDeduction(@Autowired OutboxRelay relay, CapturedOutput output) {
        var buyer = buyer();
        var sku = sku(100, 2);
        seed(buyer, sku, 2, 100, 1);
        var body = body(sku);
        problem(send("POST", PATH, null, "{}"), 401, "UNAUTHENTICATED");
        problem(send("POST", PATH, buyer.token(), body), 400, "INVALID_REQUEST");
        problem(post(buyer, "key", "{"), 400, "INVALID_REQUEST");
        var invalid = problem(post(buyer, "key", body.replace("＋８８６", "PrivateBuyer")), 400, "INVALID_REQUEST");
        assertThat(invalid.at("/details/errors/0/field").asString()).isEqualTo("recipient.phone");
        assertThat(invalid.toString()).doesNotContain("PrivateBuyer");
        var response = post(buyer, "key", body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(response.headers().firstValue("X-Correlation-Id")).isPresent();
        assertThat(response.body()).doesNotContain("Private", "0912345678", "status");
        String order = json.readTree(response.body()).get("orderId").asString();
        assertThat(jdbc.queryForMap("""
                SELECT recipient_name,phone,address FROM mercato_ordering.order_recipients WHERE order_id=?
                """, order)).containsEntry("recipient_name", "PrivateBuyer").containsEntry("phone", "0912345678")
                .containsEntry("address", "PrivateStreet");
        changePrice(sku, 300);
        delistProduct(sku);
        assertThat(post(buyer, "key", body).body()).isEqualTo(response.body());
        assertThat(jdbc.queryForMap("""
                SELECT unit_price_minor,product_title,spec_name FROM mercato_ordering.order_items WHERE order_id=?
                """, order)).containsEntry("unit_price_minor", 100L).containsEntry("product_title", "cart test")
                .containsEntry("spec_name", "black");
        assertThat(jdbc.queryForObject("""
                SELECT result_body::text FROM mercato_ordering.checkout_requests WHERE buyer_id=?
                """, String.class, buyer.id())).doesNotContain("Private", "0912345678");
        for (int i = 0; i < 20 && quantity(buyer, sku) == 2; i++) {
            relay.pollOnce();
        }
        assertThat(quantity(buyer, sku)).isOne();
        assertThat(output.getAll()).doesNotContain("PrivateBuyer", "PrivateStreet", "0912345678");
    }

    @Test
    void precedenceAllShortagesAndPermanentFencing() {
        var buyer = buyer();
        String expensive = sku(200, 1);
        String cheaper = sku(100, 1);
        String empty = sku(100, 0);
        String alsoEmpty = sku(100, 0);
        var unavailable = body("z", expensive, empty, "a");
        var missing = problem(post(buyer, "a", unavailable), 409, "ITEM_UNAVAILABLE");
        assertThat(missing.at("/details/items").toString()).isEqualTo("""
                [{"skuId":"a"},{"skuId":"z"}]""");
        var prices = body(expensive, cheaper, empty).replace(cheaper + "\",\"quantity\":1,\"expectedPriceMinor\":100",
                cheaper + "\",\"quantity\":1,\"expectedPriceMinor\":300");
        var changed = problem(post(buyer, "b", prices), 409, "PRICE_CHANGED");
        assertThat(changed.at("/details/items").size()).isEqualTo(2);
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM mercato_ordering.checkout_sessions JOIN mercato_ordering.checkout_requests
                USING (request_id) WHERE buyer_id=?
                """, Integer.class, buyer.id())).isZero();
        changePrice(expensive, 100);
        var purchase = body(empty, expensive, alsoEmpty);
        var shortItems = problem(post(buyer, "c", purchase), 409, "OUT_OF_STOCK").at("/details/items");
        assertThat(shortItems.size()).isEqualTo(2);
        assertThat(shortItems.toString()).doesNotContain("available");
        assertThat(inventory.findStock(expensive).orElseThrow().availableQty()).isOne();
        String closed = jdbc.queryForObject("""
                SELECT s.checkout_id FROM mercato_ordering.checkout_sessions s JOIN mercato_ordering.checkout_requests
                USING (request_id) WHERE buyer_id=? AND s.status='VOIDED'
                """, String.class, buyer.id());
        assertThat(inventory.findReservationStatus(closed)).contains(ReservationStatus.RELEASED);
        stock(empty, 1);
        stock(alsoEmpty, 1);
        assertThat(inventory.reserve(closed, Instant.now().plusSeconds(900), List.of(new ReservationLine(empty, 1)))
                .outcome()).isEqualTo(ReserveResult.Outcome.CHECKOUT_CLOSED);
        problem(post(buyer, "a", unavailable), 409, "ITEM_UNAVAILABLE");
        problem(post(buyer, "b", prices), 409, "PRICE_CHANGED");
        problem(post(buyer, "c", purchase), 409, "OUT_OF_STOCK");
        assertThat(post(buyer, "d", purchase).statusCode()).isEqualTo(201);
    }

    @Test
    void rateLimitsDistinctNewKeysOnly() {
        var buyer = buyer();
        var purchase = body(sku(100, 12));
        for (int i = 0; i < 10; i++) {
            assertThat(post(buyer, "key" + i, purchase).statusCode()).isEqualTo(201);
        }
        for (int i = 0; i < 2; i++) {
            var response = post(buyer, "key10", purchase);
            problem(response, 429, "RATE_LIMITED");
            assertThat(response.headers().firstValue("Retry-After")).isPresent();
        }
        assertThat(post(buyer, "key0", purchase).statusCode()).isEqualTo(201);
        problem(post(buyer, "key0", body("other")), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM mercato_ordering.checkout_requests WHERE buyer_id=?",
                Integer.class, buyer.id())).isEqualTo(10);
    }

    @Test
    void twentyConcurrentFirstRequestsPerBuyer() throws Exception {
        String left = sku(100, 20);
        String right = sku(100, 20);
        for (int round = 0; round < 20; round++) {
            var buyer = buyer();
            var results = race(20, i -> post(buyer, "same", i % 2 == 0 ? body(left, right)
                    : body(right, left).replace("＋８８６ ９１２-３４５-６７８", "0912345678")));
            assertThat(results).allSatisfy(r -> assertThat(r.statusCode()).as(r.body()).isEqualTo(201));
            assertThat(results).extracting(HttpResponse::body).containsOnly(results.getFirst().body());
        }
        assertThat(inventory.findStock(left).orElseThrow().reservedQty()).isEqualTo(20);
        assertThat(inventory.findStock(right).orElseThrow().reservedQty()).isEqualTo(20);
    }

    @Test
    void fortyBuyersOneUnit() throws Exception {
        var buyers = IntStream.range(0, 40).mapToObj(i -> buyer()).toList();
        var sku = sku(100, 1);
        var results = race(40, i -> post(buyers.get(i), "key", body(sku)));
        assertThat(results.stream().filter(r -> r.statusCode() == 201)).hasSize(1);
        assertThat(results.stream().filter(r -> r.statusCode() == 409 && r.body().contains("OUT_OF_STOCK")))
                .hasSize(39);
        assertThat(inventory.findStock(sku).orElseThrow().reservedQty()).isOne();
    }

    List<HttpResponse<String>> race(int count, IntFunction<HttpResponse<String>> call) throws Exception {
        var barrier = new CyclicBarrier(count);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = IntStream.range(0, count).mapToObj(i -> pool.submit(() -> {
                barrier.await();
                return call.apply(i);
            })).toList();
            var results = new java.util.ArrayList<HttpResponse<String>>();
            for (var future : futures) {
                results.add(future.get());
            }
            return results;
        }
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void recipientFailureAndCompensationRollbackPreserveRealReservation(CapturedOutput output) {
        Buyer buyer = buyer();
        String sku = sku(100, 1);
        String purchase = body(sku);
        // Force a diagnostic containing the recipient, then fail the final request update after release.
        jdbc.execute("""
                CREATE FUNCTION mercato_ordering.fail_recipient() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'private row %', NEW; END $$;
                CREATE TRIGGER fail_recipient BEFORE INSERT ON mercato_ordering.order_recipients
                  FOR EACH ROW EXECUTE FUNCTION mercato_ordering.fail_recipient();
                CREATE FUNCTION mercato_ordering.fail_release() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'reject compensation'; END $$;
                CREATE TRIGGER fail_release BEFORE UPDATE ON mercato_ordering.checkout_requests
                  FOR EACH ROW WHEN (OLD.checkout_id IS NOT NULL AND NEW.checkout_id IS NULL)
                  EXECUTE FUNCTION mercato_ordering.fail_release();
                """);
        try {
            var error = problem(post(buyer, "key", purchase), 503, "SERVICE_UNAVAILABLE");
            assertThat(error.toString()).doesNotContain("PrivateBuyer", "PrivateStreet", "0912345678");
            assertThat(output.getAll()).doesNotContain("PrivateBuyer", "PrivateStreet", "0912345678");
        } finally {
            jdbc.execute("""
                    DROP TRIGGER fail_recipient ON mercato_ordering.order_recipients;
                    DROP TRIGGER fail_release ON mercato_ordering.checkout_requests;
                    DROP FUNCTION mercato_ordering.fail_recipient();
                    DROP FUNCTION mercato_ordering.fail_release();
                    """);
        }
        String checkout = jdbc.queryForObject("""
                SELECT checkout_id FROM mercato_ordering.checkout_requests JOIN mercato_ordering.checkout_sessions
                USING (request_id, checkout_id) WHERE buyer_id=? AND lease_token IS NOT NULL
                AND checkout_sessions.status='OPEN'
                """, String.class, buyer.id());
        assertThat(inventory.findReservationStatus(checkout)).contains(ReservationStatus.HELD);
        assertThat(inventory.findStock(sku).orElseThrow().reservedQty()).isOne();
        jdbc.update("UPDATE mercato_ordering.checkout_requests SET lease_until=created_at WHERE buyer_id=?", buyer.id());
        changePrice(sku, 200);
        var result = post(buyer, "key", purchase);
        assertThat(result.statusCode()).as(result.body()).isEqualTo(201);
        assertThat(json.readTree(result.body()).get("checkoutId").asString()).isEqualTo(checkout);
        assertThat(inventory.findStock(sku).orElseThrow().reservedQty()).isOne();
    }

}

package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;

import io.github.joe830507.mercato.inventory.api.CheckoutOrderLookup;
import io.github.joe830507.mercato.inventory.api.CheckoutOrderState;
import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.inventory.api.ReservationStatus;
import io.github.joe830507.mercato.inventory.api.ReserveResult;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.junit.jupiter.Testcontainers;

/** INV-QA-07 B / ORD-QA-13. Simulate a stalled relay and expiry job, then run one scan at a time. */
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "mercato.inventory.orphan-scan.enabled=true",
        "mercato.inventory.orphan-scan.interval=1d",
        "mercato.ordering.expiry-scan.enabled=false",
        "mercato.outbox.relay-scheduling-enabled=false",
        "management.otlp.metrics.export.enabled=false",
        "management.tracing.export.otlp.enabled=false",
        "management.logging.export.otlp.enabled=false",
        "mercato.security.buyer.issuer-uri=" + TestTokens.BUYER_ISSUER,
        "mercato.security.staff.issuer-uri=" + TestTokens.STAFF_ISSUER,
        "mercato.security.authorization-source=database"
})
@Import(TestTokens.Decoders.class)
class CheckoutOrderLookupIntegrationTest extends CartIntegrationTestBase {

    @MockitoSpyBean
    Clock clock;

    @Autowired
    CheckoutOrderLookup lookup;

    @Autowired
    @Qualifier("orphanReservationScanJob")
    Object scanner;

    @Autowired
    MeterRegistry meters;

    @Test
    void skipsTheWholePageOnTimeoutThenSettlesOnlyConfirmedStates(@Autowired DataSource dataSource)
            throws Exception {
        String sku = sku(100, 12);
        Map<String, CheckoutOrderState> expected = new HashMap<>();
        try (var client = HttpClient.newHttpClient()) {
            for (String status : List.of("PAID", "PREPARING", "SHIPPED", "DELIVERED", "COMPLETED")) {
                expected.put(checkout(client, sku, status), CheckoutOrderState.PAID);
            }
            for (String status : List.of("PENDING_PAYMENT", "EXPIRED", "CANCELLING", "CANCELLED")) {
                expected.put(checkout(client, sku, status), CheckoutOrderState.valueOf(status));
            }
        }
        for (String session : List.of("OPEN", "VOIDED", "ABSENT")) {
            expected.put(reserveWithoutOrder(sku, session), CheckoutOrderState.NOT_FOUND);
        }
        assertThat(lookup.findStates(expected.keySet())).containsExactlyInAnyOrderEntriesOf(expected);
        assertThat(lookup.findStates(List.of())).isEmpty();
        doReturn(clock.instant().plus(Duration.ofMinutes(46))).when(clock).instant();

        try (var connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement()) {
                // Release the test lock even if a regression removes the lookup's statement timeout.
                statement.execute("SET LOCAL idle_in_transaction_session_timeout = '30s'");
                statement.execute("LOCK TABLE mercato_ordering.orders IN ACCESS EXCLUSIVE MODE");
                assertThatThrownBy(() -> lookup.findStates(expected.keySet()))
                        .rootCause().isInstanceOfSatisfying(SQLException.class, error -> {
                            assertThat(error.getSQLState()).isEqualTo("57014");
                            assertThat(error.getMessage()).contains("statement timeout");
                        });
                scan();
                assertThat(count("lookup_failed")).isEqualTo(12);
                expected.keySet().forEach(id ->
                        assertThat(inventory.findReservationStatus(id)).contains(ReservationStatus.HELD));
                assertStock(sku, 0, 12);
            } finally {
                connection.rollback();
            }
        }

        scan();
        expected.forEach((id, state) -> assertThat(inventory.findReservationStatus(id)).as(id).contains(
                switch (state) {
                    case PAID -> ReservationStatus.COMMITTED;
                    case CANCELLING, CANCELLED -> ReservationStatus.CANCELLED_RESTOCKED;
                    case EXPIRED, NOT_FOUND -> ReservationStatus.RELEASED;
                    case PENDING_PAYMENT -> ReservationStatus.HELD;
                }));
        assertStock(sku, 6, 1);
        assertThat(count("committed")).isEqualTo(5);
        assertThat(count("cancelled")).isEqualTo(2);
        assertThat(count("released")).isEqualTo(4);
        assertThat(count("skipped_pending")).isEqualTo(1);
    }

    private void scan() {
        ReflectionTestUtils.invokeMethod(scanner, "scan");
    }

    private double count(String result) {
        return meters.get("mercato_inventory_orphan_scan_total").tag("result", result).counter().count();
    }

    private void assertStock(String sku, int available, int reserved) {
        var stock = inventory.findStock(sku).orElseThrow();
        assertThat(stock.availableQty()).isEqualTo(available);
        assertThat(stock.reservedQty()).isEqualTo(reserved);
    }

    private String checkout(HttpClient client, String sku, String status) throws Exception {
        String body = """
                {"items":[{"skuId":"%s","quantity":1,"expectedPriceMinor":100,"expectedPriceVersion":1}],
                 "recipient":{"name":"Buyer","phone":"0912345678","address":"Street"}}
                """.formatted(sku);
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/checkouts"))
                .timeout(Duration.ofSeconds(20)).header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + buyer().token()).header("Idempotency-Key", id("key"))
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        String checkout = json.readTree(response.body()).get("checkoutId").asString();

        // Seed the post-checkout snapshot without invoking payment or fulfilment workflows.
        var now = Timestamp.from(clock.instant());
        boolean shipped = List.of("SHIPPED", "DELIVERED", "COMPLETED").contains(status);
        assertThat(jdbc.update("""
                UPDATE mercato_ordering.orders SET status=?, paid_at=?, shipped_at=?, carrier=?,
                    tracking_number=?, delivered_at=?, completed_at=? WHERE checkout_id=?
                """, status, List.of("PENDING_PAYMENT", "EXPIRED").contains(status) ? null : now,
                shipped ? now : null, shipped ? "carrier" : null, shipped ? "tracking" : null,
                List.of("DELIVERED", "COMPLETED").contains(status) ? now : null,
                "COMPLETED".equals(status) ? now : null, checkout)).isOne();
        return checkout;
    }

    private String reserveWithoutOrder(String sku, String session) {
        String checkout = id("chk");
        var now = clock.instant();
        var deadline = now.plus(Duration.ofMinutes(15));
        if (!session.equals("ABSENT")) {
            String request = id("req");
            jdbc.update("""
                    INSERT INTO mercato_ordering.checkout_requests
                        (request_id, buyer_id, idempotency_key, content_hash, status, created_at, updated_at)
                    VALUES (?, ?, ?, repeat('a',64), 'PROCESSING', ?, ?)
                    """, request, id("buyer"), id("key"), Timestamp.from(now), Timestamp.from(now));
            jdbc.update("""
                    INSERT INTO mercato_ordering.checkout_sessions
                        (checkout_id, request_id, status, items, currency, subtotal_minor, shipping_fee_minor,
                         discount_amount_minor, total_amount_minor, payment_deadline_at, created_at, updated_at)
                    VALUES (?, ?, ?, jsonb_build_array(jsonb_build_object('skuId', ?, 'quantity', 1)),
                            'TWD', 100, 0, 0, 100, ?, ?, ?)
                    """, checkout, request, session, sku, Timestamp.from(deadline), Timestamp.from(now),
                    Timestamp.from(now));
        }
        assertThat(inventory.reserve(checkout, deadline, List.of(new ReservationLine(sku, 1))).outcome())
                .isEqualTo(ReserveResult.Outcome.RESERVED);
        return checkout;
    }
}

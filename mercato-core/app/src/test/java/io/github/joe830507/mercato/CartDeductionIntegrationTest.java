package io.github.joe830507.mercato;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.outbox.InProcessEventPublisher;
import io.github.joe830507.mercato.libs.outbox.NonRetryableEventException;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import io.github.joe830507.mercato.libs.outbox.OutboxRelay;
import io.github.joe830507.mercato.libs.outbox.OutboxStatus;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Cart deduction with events that follow the contract of {@code mercato.order.created}, through the real Outbox,
 * relay and Inbox; the test stands in for Ordering.
 */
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
class CartDeductionIntegrationTest extends CartIntegrationTestBase {

    private static final String TOPIC = "mercato.order.events.v1";
    private static final String CREATED = "mercato.order.created";

    @Autowired
    OutboxWriter outbox;

    @Autowired
    OutboxRelay relay;

    @Autowired
    InProcessEventPublisher publisher;

    @Autowired
    PlatformTransactionManager transactions;

    @Autowired
    MeterRegistry meters;

    @Autowired
    Clock clock;

    @Test
    void anOrderTakesOnlyWhatItBoughtOnce() {
        Buyer buyer = buyer();
        seed(buyer, "sku_part", 5, 100, 1);
        seed(buyer, "sku_all", 2, 100, 1);
        seed(buyer, "sku_less", 1, 100, 1);
        seed(buyer, "sku_other", 1, 100, 1);
        double deducted = deductions("deducted");

        OutboxEvent event = deliver(order(buyer.id(),
                item("sku_part", 2), item("sku_all", 2), item("sku_less", 3), item("sku_absent", 1)));
        ContractSchemas.ORDER_CREATED.assertValid(event.payload());
        publisher.publish(event);

        assertThat(status(event)).isEqualTo("PUBLISHED");
        assertThat(quantity(buyer, "sku_part")).isEqualTo(3);
        assertThat(quantity(buyer, "sku_all")).isNull();
        assertThat(quantity(buyer, "sku_less")).isNull();
        assertThat(quantity(buyer, "sku_other")).isEqualTo(1);
        assertThat(processed(event)).isOne();
        assertThat(deductions("deducted")).isEqualTo(deducted + 1);
    }

    @Test
    void aBuyerWithoutTheItemsOrACartIsDoneAndNothingIsCreated() {
        Buyer without = buyer();
        Buyer other = buyer();
        seed(other, "sku_kept", 1, 100, 1);
        var before = rows(other);
        double nothing = deductions("nothing_to_deduct");

        deliver(order(without.id(), item("sku_kept", 1)));
        deliver(order(other.id(), item("sku_absent", 1)));

        assertThat(rows(without)).isEmpty();
        assertThat(rows(other)).isEqualTo(before);
        assertThat(deductions("nothing_to_deduct")).isEqualTo(nothing + 2);
    }

    @Test
    void otherOrderEventsAreIgnored() {
        Buyer buyer = buyer();
        seed(buyer, "sku_kept", 1, 100, 1);

        OutboxEvent event = deliver(event("mercato.order.cancelled", 1, data(buyer.id(), item("sku_kept", 1))));

        assertThat(status(event)).isEqualTo("PUBLISHED");
        assertThat(quantity(buyer, "sku_kept")).isEqualTo(1);
        assertThat(processed(event)).isZero();
    }

    @Test
    void sameEventDeliveredTwiceAtOnceTakesEffectOnce() {
        Buyer buyer = buyer();
        seed(buyer, "sku_twice", 5, 100, 1);
        OutboxEvent event = write(order(buyer.id(), item("sku_twice", 2)));

        CompletableFuture.allOf(
                CompletableFuture.runAsync(() -> publisher.publish(event)),
                CompletableFuture.runAsync(() -> publisher.publish(event))).join();

        assertThat(quantity(buyer, "sku_twice")).isEqualTo(3);
        assertThat(processed(event)).isOne();
    }

    @Test
    void anAddAtTheSameTimeLosesNothing() {
        Buyer buyer = buyer();
        String sku = sku(100, 50);
        ok(add(buyer, sku, 5));
        OutboxEvent event = write(order(buyer.id(), item(sku, 2)));

        CompletableFuture.allOf(
                CompletableFuture.runAsync(() -> publisher.publish(event)),
                CompletableFuture.runAsync(() -> ok(add(buyer, sku, 3)))).join();

        assertThat(quantity(buyer, sku)).isEqualTo(6);
    }

    /** The second of two relays waits in the Inbox, where only a timeout set before it can end the wait. */
    @Test
    void waitingForTheSameEventInTheInboxTimesOut() throws Exception {
        Buyer buyer = buyer();
        seed(buyer, "sku_wait", 5, 100, 1);
        OutboxEvent event = write(order(buyer.id(), item("sku_wait", 2)));
        assertLockTimeout(event, """
                INSERT INTO mercato_outbox.processed_events (consumer_group, event_id, event_type, processed_at)
                VALUES ('cart', CAST(? AS uuid), 'mercato.order.created', now())
                """, event.eventId().toString());

        publisher.publish(event);
        assertThat(quantity(buyer, "sku_wait")).isEqualTo(3);
    }

    @Test
    void aLockedCartTimesOutAndLeavesNoInboxRecord() throws Exception {
        Buyer buyer = buyer();
        seed(buyer, "sku_locked", 5, 100, 1);
        OutboxEvent event = write(order(buyer.id(), item("sku_locked", 2)));

        assertLockTimeout(event, "SELECT 1 FROM mercato_cart.carts WHERE buyer_id = ? FOR UPDATE", buyer.id());

        assertThat(processed(event)).isZero();
        publisher.publish(event);
        assertThat(quantity(buyer, "sku_locked")).isEqualTo(3);
    }

    @Test
    void aFailureHalfwayUndoesEverythingAndTheRedeliveryDeductsOnce() {
        Buyer buyer = buyer();
        seed(buyer, "sku_first", 5, 100, 1);
        seed(buyer, "sku_broken", 5, 100, 1);
        var before = rows(buyer);
        double errors = failures("error");
        OutboxEvent event = write(order(buyer.id(), item("sku_first", 1), item("sku_broken", 1)));
        jdbc.execute("""
                ALTER TABLE mercato_cart.cart_items
                ADD CONSTRAINT chk_test_broken CHECK (sku_id <> 'sku_broken' OR quantity = 5) NOT VALID
                """);
        try {
            assertThatThrownBy(() -> publisher.publish(event)).isNotInstanceOf(NonRetryableEventException.class);
        } finally {
            jdbc.execute("ALTER TABLE mercato_cart.cart_items DROP CONSTRAINT chk_test_broken");
        }
        assertThat(rows(buyer)).isEqualTo(before);
        assertThat(processed(event)).isZero();
        assertThat(failures("error")).isEqualTo(errors + 1);

        publisher.publish(event);
        assertThat(quantity(buyer, "sku_first")).isEqualTo(4);
        assertThat(quantity(buyer, "sku_broken")).isEqualTo(4);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"items\":[{\"skuId\":\"sku_kept\",\"quantity\":1}]}",
            "{\"customerId\":\" \",\"items\":[{\"skuId\":\"sku_kept\",\"quantity\":1}]}",
            "{\"customerId\":\"BUYER\"}",
            "{\"customerId\":\"BUYER\",\"items\":[]}",
            "{\"customerId\":\"BUYER\",\"items\":[{\"quantity\":1}]}",
            "{\"customerId\":\"BUYER\",\"items\":[{\"skuId\":\"a b\",\"quantity\":1}]}",
            "{\"customerId\":\"BUYER\",\"items\":[{\"skuId\":\"sku_kept\",\"quantity\":0}]}",
            "{\"customerId\":\"BUYER\",\"items\":[{\"skuId\":\"sku_kept\",\"quantity\":\"1\"}]}",
            "{\"customerId\":\"BUYER\",\"items\":[{\"skuId\":\"sku_kept\",\"quantity\":1.5}]}"
    })
    @SuppressWarnings("unchecked")
    void eventsBreakingTheContractFailAtOnce(String body) {
        Buyer buyer = buyer();
        seed(buyer, "sku_kept", 1, 100, 1);
        double invalid = failures("invalid_event");

        OutboxEvent event = deliver(event(CREATED, 1, json.readValue(body.replace("BUYER", buyer.id()), Map.class)));

        assertInvalid(event, invalid);
        assertThat(quantity(buyer, "sku_kept")).isEqualTo(1);
    }

    @Test
    void anUnknownSchemaVersionOrAnOverlongCustomerFailsAtOnce() {
        double invalid = failures("invalid_event");
        var unknownVersion = event(CREATED, 2, data("buyer", item("sku_kept", 1)));
        var overlongCustomer = event(CREATED, 1, data("b".repeat(129), item("sku_kept", 1)));
        assertThat(ContractSchemas.ORDER_CREATED.errors(json.writeValueAsString(unknownVersion))).isNotEmpty();
        assertThat(ContractSchemas.ORDER_CREATED.errors(json.writeValueAsString(overlongCustomer))).isNotEmpty();

        assertInvalid(deliver(unknownVersion), invalid);
        assertInvalid(deliver(overlongCustomer), invalid + 1);
    }

    private void assertInvalid(OutboxEvent event, double before) {
        assertThat(status(event)).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT retry_count FROM mercato_outbox.outbox_events WHERE event_id = ?",
                Integer.class, event.eventId())).isLessThanOrEqualTo(1);
        assertThat(processed(event)).isZero();
        assertThat(failures("invalid_event")).isEqualTo(before + 1);
    }

    private void assertLockTimeout(OutboxEvent event, String holdSql, String parameter) throws Exception {
        double timeouts = count("mercato_cart_lock_timeouts_total", "operation", "deduct");
        double errors = failures("error");
        try (Connection connection = jdbc.getDataSource().getConnection();
             PreparedStatement hold = connection.prepareStatement(holdSql)) {
            connection.setAutoCommit(false);
            hold.setString(1, parameter);
            hold.execute();
            var delivery = CompletableFuture.runAsync(() -> publisher.publish(event));
            try {
                assertThat(delivery).failsWithin(Duration.ofSeconds(8));
            } finally {
                connection.rollback();
            }
        }
        assertThat(count("mercato_cart_lock_timeouts_total", "operation", "deduct")).isEqualTo(timeouts + 1);
        assertThat(failures("error")).isEqualTo(errors + 1);
    }

    private static Map<String, Object> item(String sku, int quantity) {
        return Map.of("skuId", sku, "quantity", quantity, "unitPriceMinor", 100);
    }

    @SafeVarargs
    private Map<String, Object> data(String customerId, Map<String, Object>... items) {
        long total = Stream.of(items).mapToLong(item -> 100L * (int) item.get("quantity")).sum();
        return Map.of(
                "orderId", id("ord").substring(0, 40),
                "orderNo", "ORD-20261226-7K3M9Q",
                "customerId", customerId,
                "currency", "TWD",
                "totalAmountMinor", total,
                "items", List.of(items),
                "expiresAt", clock.instant().plus(Duration.ofMinutes(15)).toString());
    }

    /** A {@code mercato.order.created} that Ordering may publish: it is checked against the contract. */
    @SafeVarargs
    private EventEnvelope<Map<?, ?>> order(String customerId, Map<String, Object>... items) {
        EventEnvelope<Map<?, ?>> envelope = event(CREATED, 1, data(customerId, items));
        ContractSchemas.ORDER_CREATED.assertValid(json.writeValueAsString(envelope));
        return envelope;
    }

    private EventEnvelope<Map<?, ?>> event(String type, int version, Map<?, ?> data) {
        String order = data.get("orderId") instanceof String orderId ? orderId : id("ord").substring(0, 40);
        String checkout = id("chk").substring(0, 40);
        return EventEnvelope.<Map<?, ?>>builder()
                .eventId(new UuidV7Generator(clock).generate())
                .eventType(type)
                .schemaVersion(version)
                .source("mercato/ordering")
                .occurredAt(clock.instant())
                .aggregateType("order")
                .aggregateId(order)
                .checkoutId(checkout)
                .idempotencyKey(order + ":v1:" + (CREATED.equals(type) ? "created" : type))
                .correlationId(id("req").substring(0, 40))
                .data(data)
                .build();
    }

    private OutboxEvent write(EventEnvelope<Map<?, ?>> envelope) {
        return new TransactionTemplate(transactions).execute(tx -> outbox.write(TOPIC, envelope));
    }

    /** Writes the event and runs the relay until it has been published or given up. */
    private OutboxEvent deliver(EventEnvelope<Map<?, ?>> envelope) {
        OutboxEvent event = write(envelope);
        for (int poll = 0; poll < 20 && status(event).equals(OutboxStatus.PENDING.name()); poll++) {
            relay.pollOnce();
        }
        return event;
    }

    private String status(OutboxEvent event) {
        return jdbc.queryForObject("SELECT status FROM mercato_outbox.outbox_events WHERE event_id = ?",
                String.class, event.eventId());
    }

    private Integer processed(OutboxEvent event) {
        return jdbc.queryForObject("""
                SELECT count(*) FROM mercato_outbox.processed_events WHERE consumer_group = 'cart' AND event_id = ?
                """, Integer.class, event.eventId());
    }

    private double deductions(String result) {
        return count("mercato_cart_deductions_total", "result", result);
    }

    private double failures(String reason) {
        return count("mercato_cart_deduction_failures_total", "reason", reason);
    }

    private double count(String name, String... tags) {
        return meters.get(name).tags(tags).counter().count();
    }
}

package io.github.joe830507.mercato.ordering.internal;

import static io.github.joe830507.mercato.ordering.internal.OrderActorType.BUYER;
import static io.github.joe830507.mercato.ordering.internal.OrderActorType.PAYMENT;
import static io.github.joe830507.mercato.ordering.internal.OrderActorType.SYSTEM;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.CANCELLED;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.CANCELLING;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.COMPLETED;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.DELIVERED;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.EXPIRED;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.PAID;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.PENDING_PAYMENT;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.PREPARING;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.SHIPPED;
import static io.github.joe830507.mercato.ordering.internal.OrderTransitionResult.Outcome.ALREADY_IN_STATE;
import static io.github.joe830507.mercato.ordering.internal.OrderTransitionResult.Outcome.NOT_FOUND;
import static io.github.joe830507.mercato.ordering.internal.OrderTransitionResult.Outcome.REJECTED;
import static io.github.joe830507.mercato.ordering.internal.OrderTransitionResult.Outcome.SKIPPED;
import static io.github.joe830507.mercato.ordering.internal.OrderTransitionResult.Outcome.TRANSITIONED;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.SpecificationVersion;
import io.github.joe830507.mercato.inventory.api.InventoryCommandType;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Verifies the 11 order state transitions, creation history (CHECKOUT / BUYER), exhaustive
 * {@link OrderTransitionRules#targetFor} matrix (all 9 x 13 x 4 combinations), complete 54-cell
 * (9 x 6) API operation matrix, duplicate cancel preservation, missing settled_payment_id guard,
 * JSON Schema validation of {@code mercato.payment.request_refund}, microsecond timestamp precision,
 * rejection recording rules, concurrent CAS arbitration, and lock timeout metrics.
 */
class OrderStateMachineTest extends OrderingTestBase {

    private static final Schema PAYMENT_REQUEST_REFUND_SCHEMA = loadRefundSchema();

    private static Schema loadRefundSchema() {
        try {
            String content = Files.readString(Path.of(
                    "..", "..", "contracts", "json-schema", "payment-request-refund.v1.schema.json"));
            SchemaRegistryConfig config = SchemaRegistryConfig.builder()
                    .formatAssertionsEnabled(true)
                    .build();
            return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12,
                            builder -> builder.schemaRegistryConfig(config))
                    .getSchema(content, InputFormat.JSON);
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    @Test
    void creationHistoryUsesCheckoutTriggerAndBuyerActor() {
        SeededOrder order = seedPendingOrder();

        var row = JDBC.sql("""
                SELECT order_version, from_status, to_status, trigger_code, actor_type, actor_id, reason
                  FROM mercato_ordering.order_status_history
                 WHERE order_id = :id
                """)
                .param("id", order.orderId())
                .query((rs, n) -> new Object[] {
                        rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7)
                })
                .single();

        assertThat(row[0]).isEqualTo(1L);
        assertThat(row[1]).isNull();
        assertThat(row[2]).isEqualTo("PENDING_PAYMENT");
        assertThat(row[3]).isEqualTo("CHECKOUT");
        assertThat(row[4]).isEqualTo("BUYER");
        assertThat(row[5]).isEqualTo(order.buyerId());
        assertThat(row[6]).isNull();

        // CHECKOUT is creation history only, never a state transition
        assertThatThrownBy(() -> new OrderTransitionRequest(
                order.orderId(), OrderTrigger.CHECKOUT, BUYER, order.buyerId(),
                null, null, null, null, null, null, null, null, "corr-1", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void targetForAllowsExactlyTheSection32CombinationsAcrossAllStatusTriggerActorTriples() {
        record Triple(OrderStatus from, OrderTrigger trigger, OrderActorType actor) {
        }

        Map<Triple, OrderStatus> expectedAllowed = Map.ofEntries(
                Map.entry(new Triple(PENDING_PAYMENT, OrderTrigger.PAYMENT_CONFIRMED, PAYMENT), PAID),
                Map.entry(new Triple(PENDING_PAYMENT, OrderTrigger.PAYMENT_TIMEOUT, SYSTEM), EXPIRED),
                Map.entry(new Triple(PENDING_PAYMENT, OrderTrigger.LATE_PAYMENT, PAYMENT), EXPIRED),
                Map.entry(new Triple(PENDING_PAYMENT, OrderTrigger.BUYER_CANCEL, BUYER), CANCELLED),
                Map.entry(new Triple(EXPIRED, OrderTrigger.PAYMENT_RECOVERED, PAYMENT), PAID),
                Map.entry(new Triple(PAID, OrderTrigger.ACCEPT, OrderActorType.STAFF), PREPARING),
                Map.entry(new Triple(PAID, OrderTrigger.BUYER_CANCEL, BUYER), CANCELLING),
                Map.entry(new Triple(PAID, OrderTrigger.STAFF_CANCEL, OrderActorType.STAFF), CANCELLING),
                Map.entry(new Triple(PREPARING, OrderTrigger.BUYER_CANCEL, BUYER), CANCELLING),
                Map.entry(new Triple(PREPARING, OrderTrigger.STAFF_CANCEL, OrderActorType.STAFF), CANCELLING),
                Map.entry(new Triple(PREPARING, OrderTrigger.SHIP, OrderActorType.STAFF), SHIPPED),
                Map.entry(new Triple(SHIPPED, OrderTrigger.DELIVER, OrderActorType.STAFF), DELIVERED),
                Map.entry(new Triple(DELIVERED, OrderTrigger.CONFIRM_RECEIPT, BUYER), COMPLETED),
                Map.entry(new Triple(DELIVERED, OrderTrigger.AUTO_COMPLETE, SYSTEM), COMPLETED),
                Map.entry(new Triple(CANCELLING, OrderTrigger.REFUND_COMPLETED, PAYMENT), CANCELLED)
        );

        int checked = 0;
        int allowedCount = 0;
        for (OrderStatus from : OrderStatus.values()) {
            for (OrderTrigger trigger : OrderTrigger.values()) {
                for (OrderActorType actor : OrderActorType.values()) {
                    checked++;
                    Optional<OrderStatus> actual = OrderTransitionRules.targetFor(from, trigger, actor);
                    OrderStatus expected = expectedAllowed.get(new Triple(from, trigger, actor));
                    assertThat(actual)
                            .as("(%s, %s, %s)", from, trigger, actor)
                            .isEqualTo(Optional.ofNullable(expected));
                    if (actual.isPresent()) {
                        allowedCount++;
                    }
                }
            }
        }
        assertThat(checked).isEqualTo(OrderStatus.values().length * OrderTrigger.values().length * OrderActorType.values().length);
        assertThat(allowedCount).isEqualTo(expectedAllowed.size());
    }

    @Test
    void allElevenTransitionsCommitHistoryAndSchemaValidOutboxCommands() throws Exception {
        // 1. PENDING_PAYMENT -> PAID (PAYMENT_CONFIRMED) -> commit_reservation
        SeededOrder o1 = seedPendingOrder();
        Instant paidAt = clock.instant();
        OrderTransitionResult r1 = stateMachine.transition(
                OrderTransitionRequest.paymentConfirmed(o1.orderId(), paidAt, "corr-1", "evt-1"));
        assertThat(r1.outcome()).isEqualTo(TRANSITIONED);
        assertThat(r1.currentStatus()).isEqualTo(PAID);
        assertThat(r1.version()).isEqualTo(2L);
        List<OutboxRow> o1Events = outboxEventsForCheckout(o1.checkoutId());
        assertThat(o1Events).hasSize(1);
        assertThat(o1Events.getFirst().topic()).isEqualTo(InventoryCommandType.TOPIC);
        assertThat(o1Events.getFirst().eventType()).isEqualTo(InventoryCommandType.COMMIT.eventType());
        assertThat(o1Events.getFirst().idempotencyKey()).isEqualTo(o1.orderId() + ":v2:commit");

        // 2. PENDING_PAYMENT -> EXPIRED (PAYMENT_TIMEOUT) -> release_reservation
        SeededOrder o2 = seedPendingOrder();
        clock.set(o2.deadline());
        OrderTransitionResult r2 = stateMachine.transition(
                OrderTransitionRequest.paymentTimeout(o2.orderId(), "corr-2"));
        assertThat(r2.outcome()).isEqualTo(TRANSITIONED);
        assertThat(r2.currentStatus()).isEqualTo(EXPIRED);
        List<OutboxRow> o2Events = outboxEventsForCheckout(o2.checkoutId());
        assertThat(o2Events).hasSize(1);
        assertThat(o2Events.getFirst().eventType()).isEqualTo(InventoryCommandType.RELEASE.eventType());
        assertThat(o2Events.getFirst().idempotencyKey()).isEqualTo(o2.orderId() + ":v2:release");

        // 3. PENDING_PAYMENT -> EXPIRED (LATE_PAYMENT) -> release_reservation + request_refund (validated by JSON Schema)
        SeededOrder o3 = seedPendingOrder();
        String latePayId = newId("pay");
        OrderTransitionResult r3 = stateMachine.transition(
                OrderTransitionRequest.latePayment(o3.orderId(), latePayId, 128000L, "TWD", "corr-3", "evt-3"));
        assertThat(r3.outcome()).isEqualTo(TRANSITIONED);
        assertThat(r3.currentStatus()).isEqualTo(EXPIRED);
        List<OutboxRow> o3Events = outboxEventsForCheckout(o3.checkoutId());
        assertThat(o3Events).hasSize(2);
        assertThat(o3Events.get(0).topic()).isEqualTo(InventoryCommandType.TOPIC);
        assertThat(o3Events.get(0).eventType()).isEqualTo(InventoryCommandType.RELEASE.eventType());
        assertThat(o3Events.get(1).topic()).isEqualTo(EventTopics.PAYMENT_COMMANDS_V1);
        assertThat(o3Events.get(1).eventType()).isEqualTo(PaymentRequestRefundCommand.EVENT_TYPE);
        assertThat(o3Events.get(1).idempotencyKey()).isEqualTo(latePayId + ":refund");
        assertThat(PAYMENT_REQUEST_REFUND_SCHEMA.validate(o3Events.get(1).payload(), InputFormat.JSON))
                .as("LATE_PAYMENT request_refund must satisfy payment-request-refund.v1.schema.json")
                .isEmpty();
        JsonNode lateRefundEnvelope = OBJECT_MAPPER.readTree(o3Events.get(1).payload());
        assertThat(lateRefundEnvelope.get("aggregateType").asString()).isEqualTo("payment");
        assertThat(lateRefundEnvelope.get("aggregateId").asString()).isEqualTo(latePayId);
        assertThat(lateRefundEnvelope.get("aggregateVersion").asLong()).isEqualTo(1L);
        assertThat(lateRefundEnvelope.get("data").get("paymentId").asString()).isEqualTo(latePayId);
        assertThat(lateRefundEnvelope.get("data").get("amountMinor").asLong()).isEqualTo(128000L);
        assertThat(lateRefundEnvelope.get("data").get("currency").asString()).isEqualTo("TWD");
        assertThat(lateRefundEnvelope.get("data").get("reasonCode").asString()).isEqualTo("LATE_PAYMENT");

        // 4. PENDING_PAYMENT -> CANCELLED (BUYER_CANCEL) -> release_reservation, no refund
        SeededOrder o4 = seedPendingOrder();
        OrderTransitionResult r4 = stateMachine.transition(
                OrderTransitionRequest.buyerCancel(o4.orderId(), o4.buyerId(), "no longer needed", "corr-4"));
        assertThat(r4.outcome()).isEqualTo(TRANSITIONED);
        assertThat(r4.currentStatus()).isEqualTo(CANCELLED);
        List<OutboxRow> o4Events = outboxEventsForCheckout(o4.checkoutId());
        assertThat(o4Events).hasSize(1);
        assertThat(o4Events.getFirst().eventType()).isEqualTo(InventoryCommandType.RELEASE.eventType());

        // 5. EXPIRED -> PAID (PAYMENT_RECOVERED) -> no outbox (reacquire already committed)
        SeededOrder o5 = seedOrderInStatus(EXPIRED);
        int beforeO5Events = outboxEventsForCheckout(o5.checkoutId()).size();
        OrderTransitionResult r5 = stateMachine.transition(
                OrderTransitionRequest.paymentRecovered(o5.orderId(), clock.instant(), "corr-5", "evt-5"));
        assertThat(r5.outcome()).isEqualTo(TRANSITIONED);
        assertThat(r5.currentStatus()).isEqualTo(PAID);
        assertThat(outboxEventsForCheckout(o5.checkoutId())).hasSize(beforeO5Events);

        // 6, 8, 9, 10a: PAID -> PREPARING (ACCEPT) -> SHIPPED (SHIP) -> DELIVERED (DELIVER) -> COMPLETED (CONFIRM_RECEIPT)
        SeededOrder o6 = seedOrderInStatus(PAID);
        assertThat(stateMachine.transition(OrderTransitionRequest.accept(o6.orderId(), STAFF, "corr-6a")).outcome())
                .isEqualTo(TRANSITIONED);
        assertThat(stateMachine.transition(
                OrderTransitionRequest.ship(o6.orderId(), STAFF, "TCAT", "TRK-999", "corr-6b")).outcome())
                .isEqualTo(TRANSITIONED);
        assertThat(stateMachine.transition(OrderTransitionRequest.deliver(o6.orderId(), STAFF, "corr-6c")).outcome())
                .isEqualTo(TRANSITIONED);
        assertThat(stateMachine.transition(
                OrderTransitionRequest.confirmReceipt(o6.orderId(), o6.buyerId(), "corr-6d")).outcome())
                .isEqualTo(TRANSITIONED);

        // 10b. DELIVERED -> COMPLETED (AUTO_COMPLETE) with exact 7d +/- 1ms boundary
        SeededOrder oAuto = seedOrderInStatus(DELIVERED);
        Instant deliveredAt = clock.instant();
        clock.set(deliveredAt.plus(Duration.ofDays(7)).minusMillis(1));
        assertThat(stateMachine.transition(
                OrderTransitionRequest.autoComplete(oAuto.orderId(), Duration.ofDays(7), "corr-auto-1")).outcome())
                .isEqualTo(SKIPPED);
        assertThat(rejectionCount(oAuto.orderId())).isZero();

        clock.set(deliveredAt.plus(Duration.ofDays(7)));
        OrderTransitionResult rAuto = stateMachine.transition(
                OrderTransitionRequest.autoComplete(oAuto.orderId(), Duration.ofDays(7), "corr-auto-2"));
        assertThat(rAuto.outcome()).isEqualTo(TRANSITIONED);
        assertThat(rAuto.currentStatus()).isEqualTo(COMPLETED);

        // 7 & 11. PREPARING -> CANCELLING (STAFF_CANCEL) -> cancel_restock + request_refund (schema-validated) -> CANCELLED
        SeededOrder oCancel = seedOrderInStatus(PREPARING);
        String expectedSettledPaymentId = JDBC.sql(
                        "SELECT settled_payment_id FROM mercato_ordering.checkout_sessions WHERE checkout_id = :chk")
                .param("chk", oCancel.checkoutId())
                .query(String.class)
                .single();
        int beforeCancelEvents = outboxEventsForCheckout(oCancel.checkoutId()).size();
        OrderTransitionResult rCancel = stateMachine.transition(
                OrderTransitionRequest.staffCancel(oCancel.orderId(), STAFF, "out of region", "corr-7"));
        assertThat(rCancel.outcome()).isEqualTo(TRANSITIONED);
        assertThat(rCancel.currentStatus()).isEqualTo(CANCELLING);
        List<OutboxRow> afterCancelEvents = outboxEventsForCheckout(oCancel.checkoutId());
        assertThat(afterCancelEvents).hasSize(beforeCancelEvents + 2);
        OutboxRow restockEvent = afterCancelEvents.get(beforeCancelEvents);
        OutboxRow refundEvent = afterCancelEvents.get(beforeCancelEvents + 1);
        assertThat(restockEvent.topic()).isEqualTo(InventoryCommandType.TOPIC);
        assertThat(restockEvent.eventType()).isEqualTo(InventoryCommandType.CANCEL_RESTOCK.eventType());
        assertThat(restockEvent.idempotencyKey()).isEqualTo(oCancel.orderId() + ":v4:cancel_restock");
        assertThat(refundEvent.topic()).isEqualTo(EventTopics.PAYMENT_COMMANDS_V1);
        assertThat(refundEvent.eventType()).isEqualTo(PaymentRequestRefundCommand.EVENT_TYPE);
        assertThat(refundEvent.idempotencyKey()).isEqualTo(expectedSettledPaymentId + ":refund");
        assertThat(refundEvent.payload()).doesNotContain("out of region");
        assertThat(PAYMENT_REQUEST_REFUND_SCHEMA.validate(refundEvent.payload(), InputFormat.JSON))
                .as("ORDER_CANCELLED request_refund must satisfy payment-request-refund.v1.schema.json")
                .isEmpty();
        JsonNode cancelRefundEnvelope = OBJECT_MAPPER.readTree(refundEvent.payload());
        assertThat(cancelRefundEnvelope.get("aggregateId").asString()).isEqualTo(expectedSettledPaymentId);
        assertThat(cancelRefundEnvelope.get("data").get("checkoutId").asString()).isEqualTo(oCancel.checkoutId());
        assertThat(cancelRefundEnvelope.get("data").get("orderId").asString()).isEqualTo(oCancel.orderId());
        assertThat(cancelRefundEnvelope.get("data").get("paymentId").asString()).isEqualTo(expectedSettledPaymentId);
        assertThat(cancelRefundEnvelope.get("data").get("amountMinor").asLong()).isEqualTo(128000L);
        assertThat(cancelRefundEnvelope.get("data").get("currency").asString()).isEqualTo("TWD");
        assertThat(cancelRefundEnvelope.get("data").get("reasonCode").asString()).isEqualTo("ORDER_CANCELLED");

        OrderTransitionResult rRefundDone = stateMachine.transition(
                OrderTransitionRequest.refundCompleted(oCancel.orderId(), "corr-11", "evt-11"));
        assertThat(rRefundDone.outcome()).isEqualTo(TRANSITIONED);
        assertThat(rRefundDone.currentStatus()).isEqualTo(CANCELLED);
    }

    @Test
    void completeFiftyFourCellApiOperationMatrixMatchesSection32() {
        // Every one of the 9 statuses x 6 API operations (54 cells) tested on its own independent order,
        // plus SHIPPED re-ship with different carrier and different tracking number.
        enum ApiOp { BUYER_CANCEL, STAFF_CANCEL, ACCEPT, SHIP_SAME, DELIVER, CONFIRM_RECEIPT }

        int cellsTested = 0;
        for (OrderStatus status : OrderStatus.values()) {
            for (ApiOp op : ApiOp.values()) {
                cellsTested++;
                SeededOrder order = seedOrderInStatus(status);
                String corr = "corr-matrix-" + status + "-" + op;
                OrderTransitionRequest request = switch (op) {
                    case BUYER_CANCEL -> OrderTransitionRequest.buyerCancel(
                            order.orderId(), order.buyerId(), "buyer cancel reason", corr);
                    case STAFF_CANCEL -> OrderTransitionRequest.staffCancel(
                            order.orderId(), STAFF, "staff cancel reason", corr);
                    case ACCEPT -> OrderTransitionRequest.accept(order.orderId(), STAFF, corr);
                    case SHIP_SAME -> OrderTransitionRequest.ship(
                            order.orderId(), STAFF, "TCAT", "TRK-123456", corr);
                    case DELIVER -> OrderTransitionRequest.deliver(order.orderId(), STAFF, corr);
                    case CONFIRM_RECEIPT -> OrderTransitionRequest.confirmReceipt(
                            order.orderId(), order.buyerId(), corr);
                };

                OrderTransitionResult.Outcome expected = switch (op) {
                    case BUYER_CANCEL -> switch (status) {
                        case PENDING_PAYMENT, PAID, PREPARING -> TRANSITIONED;
                        case CANCELLING, CANCELLED -> ALREADY_IN_STATE;
                        case SHIPPED, DELIVERED, COMPLETED, EXPIRED -> REJECTED;
                    };
                    case STAFF_CANCEL -> switch (status) {
                        case PAID, PREPARING -> TRANSITIONED;
                        case CANCELLING, CANCELLED -> ALREADY_IN_STATE;
                        case PENDING_PAYMENT, SHIPPED, DELIVERED, COMPLETED, EXPIRED -> REJECTED;
                    };
                    case ACCEPT -> switch (status) {
                        case PAID -> TRANSITIONED;
                        case PREPARING -> ALREADY_IN_STATE;
                        case PENDING_PAYMENT, SHIPPED, DELIVERED, COMPLETED, CANCELLING, CANCELLED, EXPIRED -> REJECTED;
                    };
                    case SHIP_SAME -> switch (status) {
                        case PREPARING -> TRANSITIONED;
                        case SHIPPED -> ALREADY_IN_STATE;
                        case PENDING_PAYMENT, PAID, DELIVERED, COMPLETED, CANCELLING, CANCELLED, EXPIRED -> REJECTED;
                    };
                    case DELIVER -> switch (status) {
                        case SHIPPED -> TRANSITIONED;
                        case DELIVERED -> ALREADY_IN_STATE;
                        case PENDING_PAYMENT, PAID, PREPARING, COMPLETED, CANCELLING, CANCELLED, EXPIRED -> REJECTED;
                    };
                    case CONFIRM_RECEIPT -> switch (status) {
                        case DELIVERED -> TRANSITIONED;
                        case COMPLETED -> ALREADY_IN_STATE;
                        case PENDING_PAYMENT, PAID, PREPARING, SHIPPED, CANCELLING, CANCELLED, EXPIRED -> REJECTED;
                    };
                };

                OrderTransitionResult result = stateMachine.transition(request);
                assertThat(result.outcome())
                        .as("API matrix cell (%s, %s)", status, op)
                        .isEqualTo(expected);
                assertThat(rejectionCount(order.orderId()))
                        .as("Rejection count for (%s, %s)", status, op)
                        .isEqualTo(expected == REJECTED ? 1 : 0);
            }
        }
        assertThat(cellsTested).isEqualTo(54);

        // SHIPPED with different tracking number or different carrier -> REJECTED + rejection row
        SeededOrder shippedDiffTracking = seedOrderInStatus(SHIPPED);
        assertThat(stateMachine.transition(
                OrderTransitionRequest.ship(shippedDiffTracking.orderId(), STAFF, "TCAT", "TRK-OTHER", "corr-ship-dt"))
                .outcome()).isEqualTo(REJECTED);
        assertThat(rejectionCount(shippedDiffTracking.orderId())).isEqualTo(1);

        SeededOrder shippedDiffCarrier = seedOrderInStatus(SHIPPED);
        assertThat(stateMachine.transition(
                OrderTransitionRequest.ship(shippedDiffCarrier.orderId(), STAFF, "HCT", "TRK-123456", "corr-ship-dc"))
                .outcome()).isEqualTo(REJECTED);
        assertThat(rejectionCount(shippedDiffCarrier.orderId())).isEqualTo(1);

        // Buyer ownership isolation: another buyer gets NOT_FOUND and writes no rejection
        SeededOrder otherBuyerOrder = seedPendingOrder();
        OrderTransitionResult wrongBuyer = stateMachine.transition(
                OrderTransitionRequest.buyerCancel(otherBuyerOrder.orderId(), newId("acc_other"), "hijack", "c"));
        assertThat(wrongBuyer.outcome()).isEqualTo(NOT_FOUND);
        assertThat(rejectionCount(otherBuyerOrder.orderId())).isZero();
    }

    @Test
    void duplicateCancelPreservesOriginalReasonAndAddsNoHistory() {
        SeededOrder order = seedOrderInStatus(PAID);
        String originalReason = "first cancellation reason";

        OrderTransitionResult first = stateMachine.transition(
                OrderTransitionRequest.buyerCancel(order.orderId(), order.buyerId(), originalReason, "corr-dup-1"));
        assertThat(first.outcome()).isEqualTo(TRANSITIONED);
        int historyCountAfterFirst = historyCount(order.orderId());
        int outboxCountAfterFirst = outboxEventsForCheckout(order.checkoutId()).size();

        // Replay with a different reason (both BUYER and STAFF)
        OrderTransitionResult secondBuyer = stateMachine.transition(
                OrderTransitionRequest.buyerCancel(order.orderId(), order.buyerId(), "second different reason", "corr-dup-2"));
        assertThat(secondBuyer.outcome()).isEqualTo(ALREADY_IN_STATE);

        OrderTransitionResult secondStaff = stateMachine.transition(
                OrderTransitionRequest.staffCancel(order.orderId(), STAFF, "staff override reason", "corr-dup-3"));
        assertThat(secondStaff.outcome()).isEqualTo(ALREADY_IN_STATE);

        assertThat(historyCount(order.orderId())).isEqualTo(historyCountAfterFirst);
        assertThat(outboxEventsForCheckout(order.checkoutId())).hasSize(outboxCountAfterFirst);
        assertThat(rejectionCount(order.orderId())).isZero();

        String storedReason = JDBC.sql("""
                SELECT reason FROM mercato_ordering.order_status_history
                 WHERE order_id = :id AND to_status = 'CANCELLING'
                """)
                .param("id", order.orderId())
                .query(String.class)
                .single();
        assertThat(storedReason).isEqualTo(originalReason);
    }

    @Test
    void cancellingPaidOrderWithoutSettledPaymentIdThrowsAndLeavesDataUnchanged() {
        SeededOrder order = seedPendingOrder();
        // Transition to PAID without setting checkout_sessions.settled_payment_id (corrupt state guard)
        assertThat(stateMachine.transition(
                OrderTransitionRequest.paymentConfirmed(order.orderId(), clock.instant(), "corr-pay", "evt-pay"))
                .outcome()).isEqualTo(TRANSITIONED);

        int historyBefore = historyCount(order.orderId());
        int outboxBefore = outboxEventsForCheckout(order.checkoutId()).size();

        assertThatThrownBy(() -> stateMachine.transition(
                OrderTransitionRequest.buyerCancel(order.orderId(), order.buyerId(), "cancel corrupt order", "corr-bad")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("settled_payment_id");

        String statusAfter = JDBC.sql("SELECT status FROM mercato_ordering.orders WHERE order_id = :id")
                .param("id", order.orderId())
                .query(String.class)
                .single();
        assertThat(statusAfter).isEqualTo("PAID");
        assertThat(historyCount(order.orderId())).isEqualTo(historyBefore);
        assertThat(outboxEventsForCheckout(order.checkoutId())).hasSize(outboxBefore);
        assertThat(rejectionCount(order.orderId())).isZero();
    }

    @Test
    void timestampsAreTruncatedToMicrosecondsSoFirstResponseMatchesReplay() {
        SeededOrder order = seedOrderInStatus(PAID);
        Instant nanosTime = Instant.parse("2027-01-02T04:05:06.123456789Z");
        Instant expectedMicros = nanosTime.truncatedTo(ChronoUnit.MICROS);
        clock.set(nanosTime);

        OrderTransitionResult first = stateMachine.transition(
                OrderTransitionRequest.accept(order.orderId(), STAFF, "corr-micro-1"));
        assertThat(first.outcome()).isEqualTo(TRANSITIONED);
        assertThat(first.updatedAt()).isEqualTo(expectedMicros);

        // Replay reads updated_at back from PostgreSQL (microsecond precision)
        OrderTransitionResult replay = stateMachine.transition(
                OrderTransitionRequest.accept(order.orderId(), STAFF, "corr-micro-2"));
        assertThat(replay.outcome()).isEqualTo(ALREADY_IN_STATE);
        assertThat(replay.updatedAt()).isEqualTo(first.updatedAt());
    }

    @Test
    void systemAndPaymentActorsNeverWriteTransitionRejections() {
        SeededOrder paid = seedOrderInStatus(PAID);

        assertThat(stateMachine.transition(OrderTransitionRequest.paymentTimeout(paid.orderId(), "corr-s1")).outcome())
                .isEqualTo(SKIPPED);
        assertThat(stateMachine.transition(
                OrderTransitionRequest.autoComplete(paid.orderId(), Duration.ofDays(7), "corr-s2")).outcome())
                .isEqualTo(SKIPPED);
        assertThat(stateMachine.transition(
                OrderTransitionRequest.paymentConfirmed(paid.orderId(), clock.instant(), "corr-p1", "e1")).outcome())
                .isEqualTo(REJECTED);
        assertThat(stateMachine.transition(
                OrderTransitionRequest.paymentRecovered(paid.orderId(), clock.instant(), "corr-p2", "e2")).outcome())
                .isEqualTo(REJECTED);
        assertThat(stateMachine.transition(
                OrderTransitionRequest.latePayment(paid.orderId(), newId("pay"), 128000L, "TWD", "corr-p3", "e3")).outcome())
                .isEqualTo(REJECTED);
        assertThat(stateMachine.transition(
                OrderTransitionRequest.refundCompleted(paid.orderId(), "corr-p4", "e4")).outcome())
                .isEqualTo(REJECTED);

        assertThat(rejectionCount(paid.orderId())).isZero();
    }

    @Test
    void cancelVsShipRaceArbitratesCleanlyAcrossOneHundredRounds() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 100; round++) {
                SeededOrder order = seedOrderInStatus(PREPARING);
                int baseOutboxCount = outboxEventsForCheckout(order.checkoutId()).size();
                CyclicBarrier barrier = new CyclicBarrier(2);

                boolean staff = round % 2 == 0;
                Callable<OrderTransitionResult> cancelTask = () -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return stateMachine.transition(staff
                            ? OrderTransitionRequest.staffCancel(order.orderId(), STAFF, "staff cancel race", "corr-staff")
                            : OrderTransitionRequest.buyerCancel(
                            order.orderId(), order.buyerId(), "buyer cancel race", "corr-cancel-" + order.orderId()));
                };
                Callable<OrderTransitionResult> shipTask = () -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return stateMachine.transition(OrderTransitionRequest.ship(
                            order.orderId(), STAFF, "TCAT", "TRK-RACE-01", "corr-ship-" + order.orderId()));
                };

                Future<OrderTransitionResult> fCancel = pool.submit(cancelTask);
                Future<OrderTransitionResult> fShip = pool.submit(shipTask);
                OrderTransitionResult cancelRes = fCancel.get(10, TimeUnit.SECONDS);
                OrderTransitionResult shipRes = fShip.get(10, TimeUnit.SECONDS);

                if (shipRes.outcome() == TRANSITIONED) {
                    assertThat(cancelRes.outcome()).isEqualTo(REJECTED);
                    assertThat(outboxEventsForCheckout(order.checkoutId())).hasSize(baseOutboxCount);
                } else {
                    assertThat(cancelRes.outcome()).isEqualTo(TRANSITIONED);
                    assertThat(shipRes.outcome()).isEqualTo(REJECTED);
                    assertThat(outboxEventsForCheckout(order.checkoutId())).hasSize(baseOutboxCount + 2);
                }
                assertThat(rejectionCount(order.orderId())).isEqualTo(1);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void lockTimeoutCountsMetricAndLeavesOrderUnchanged() throws Exception {
        SeededOrder order = seedOrderInStatus(PAID);
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        ExecutorService holder = Executors.newSingleThreadExecutor();
        try {
            Future<?> holdFuture = holder.submit(() -> TX.executeWithoutResult(tx -> {
                JDBC.sql("SELECT order_id FROM mercato_ordering.orders WHERE order_id = :id FOR UPDATE")
                        .param("id", order.orderId())
                        .query(String.class)
                        .single();
                locked.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));

            assertThat(locked.await(5, TimeUnit.SECONDS)).isTrue();
            double before = meterRegistry.get(OrderingMetrics.LOCK_TIMEOUTS_METRIC_NAME)
                    .tag("operation", "transition")
                    .counter()
                    .count();

            assertThatThrownBy(() -> stateMachine.transition(
                    OrderTransitionRequest.accept(order.orderId(), STAFF, "corr-lock")))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("lock timeout");

            double after = meterRegistry.get(OrderingMetrics.LOCK_TIMEOUTS_METRIC_NAME)
                    .tag("operation", "transition")
                    .counter()
                    .count();
            assertThat(after).isEqualTo(before + 1.0);

            release.countDown();
            holdFuture.get(5, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            holder.shutdownNow();
        }
    }

    private int historyCount(String orderId) {
        return JDBC.sql("SELECT COUNT(*) FROM mercato_ordering.order_status_history WHERE order_id = :id")
                .param("id", orderId)
                .query(Integer.class)
                .single();
    }
}

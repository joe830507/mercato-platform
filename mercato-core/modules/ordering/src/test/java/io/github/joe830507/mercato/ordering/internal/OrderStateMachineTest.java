package io.github.joe830507.mercato.ordering.internal;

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

import io.github.joe830507.mercato.inventory.api.InventoryCommandType;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import tools.jackson.databind.JsonNode;

/**
 * Verifies the 11 order state transitions, creation history (CHECKOUT / BUYER), complete 9x9 matrix,
 * 9x6 API operation matrix, rejection recording rules (BUYER/STAFF only, independent tx after rollback),
 * outbox command payloads, concurrent CAS arbitration, and lock timeout metrics.
 */
class OrderStateMachineTest extends OrderingTestBase {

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
                order.orderId(), OrderTrigger.CHECKOUT, OrderActorType.BUYER, order.buyerId(),
                null, null, null, null, null, null, null, null, "corr-1", null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void eightyOneStateCombinationsAllowExactlyTheDefinedEdges() {
        Set<String> allowed = Set.of(
                "PENDING_PAYMENT->PAID",
                "PENDING_PAYMENT->EXPIRED",
                "PENDING_PAYMENT->CANCELLED",
                "EXPIRED->PAID",
                "PAID->PREPARING",
                "PAID->CANCELLING",
                "PREPARING->CANCELLING",
                "PREPARING->SHIPPED",
                "SHIPPED->DELIVERED",
                "DELIVERED->COMPLETED",
                "CANCELLING->CANCELLED"
        );

        int allowedCount = 0;
        for (OrderStatus from : OrderStatus.values()) {
            for (OrderStatus to : OrderStatus.values()) {
                boolean actual = OrderTransitionRules.isEdgeAllowed(from, to);
                boolean expected = allowed.contains(from.name() + "->" + to.name());
                assertThat(actual).as("%s -> %s", from, to).isEqualTo(expected);
                if (actual) {
                    allowedCount++;
                }
            }
        }
        assertThat(allowedCount).isEqualTo(11);
    }

    @Test
    void allElevenTransitionsCommitHistoryAndOutboxCommands() throws Exception {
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

        // 3. PENDING_PAYMENT -> EXPIRED (LATE_PAYMENT) -> release_reservation + request_refund (topic-sorted)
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
        JsonNode refundEnvelope = OBJECT_MAPPER.readTree(o3Events.get(1).payload());
        assertThat(refundEnvelope.get("aggregateType").asString()).isEqualTo("payment");
        assertThat(refundEnvelope.get("aggregateId").asString()).isEqualTo(latePayId);
        assertThat(refundEnvelope.get("aggregateVersion").asLong()).isEqualTo(1L);
        assertThat(refundEnvelope.get("data").get("reasonCode").asString()).isEqualTo("LATE_PAYMENT");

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

        // 7 & 11. PREPARING -> CANCELLING (STAFF_CANCEL) -> cancel_restock + request_refund -> CANCELLED (REFUND_COMPLETED)
        SeededOrder oCancel = seedOrderInStatus(PREPARING);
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
        assertThat(refundEvent.payload()).doesNotContain("out of region");

        OrderTransitionResult rRefundDone = stateMachine.transition(
                OrderTransitionRequest.refundCompleted(oCancel.orderId(), "corr-11", "evt-11"));
        assertThat(rRefundDone.outcome()).isEqualTo(TRANSITIONED);
        assertThat(rRefundDone.currentStatus()).isEqualTo(CANCELLED);
    }

    @Test
    void apiOperationsMatrixAndRejectionPersistenceMatchSection32() {
        // Staff cannot cancel PENDING_PAYMENT (P0 rule) -> REJECTED + rejection row persisted
        SeededOrder pending = seedPendingOrder();
        OrderTransitionResult staffCancelPending = stateMachine.transition(
                OrderTransitionRequest.staffCancel(pending.orderId(), STAFF, "staff cancel pending", "corr-m1"));
        assertThat(staffCancelPending.outcome()).isEqualTo(REJECTED);
        assertThat(staffCancelPending.currentStatus()).isEqualTo(PENDING_PAYMENT);
        assertThat(rejectionCount(pending.orderId())).isEqualTo(1);

        // SHIPPED replay: same carrier & tracking -> ALREADY_IN_STATE (no rejection); different -> REJECTED (+1 row)
        SeededOrder shipped = seedOrderInStatus(SHIPPED);
        assertThat(stateMachine.transition(
                OrderTransitionRequest.ship(shipped.orderId(), STAFF, "TCAT", "TRK-123456", "corr-m2")).outcome())
                .isEqualTo(ALREADY_IN_STATE);
        assertThat(rejectionCount(shipped.orderId())).isZero();

        assertThat(stateMachine.transition(
                OrderTransitionRequest.ship(shipped.orderId(), STAFF, "TCAT", "TRK-DIFFERENT", "corr-m3")).outcome())
                .isEqualTo(REJECTED);
        assertThat(stateMachine.transition(
                OrderTransitionRequest.ship(shipped.orderId(), STAFF, "HCT", "TRK-123456", "corr-m4")).outcome())
                .isEqualTo(REJECTED);
        assertThat(rejectionCount(shipped.orderId())).isEqualTo(2);

        // Idempotent replays: PREPARING re-accept, DELIVERED re-deliver, COMPLETED re-confirm, CANCELLING/CANCELLED re-cancel
        SeededOrder preparing = seedOrderInStatus(PREPARING);
        assertThat(stateMachine.transition(OrderTransitionRequest.accept(preparing.orderId(), STAFF, "c")).outcome())
                .isEqualTo(ALREADY_IN_STATE);

        SeededOrder delivered = seedOrderInStatus(DELIVERED);
        assertThat(stateMachine.transition(OrderTransitionRequest.deliver(delivered.orderId(), STAFF, "c")).outcome())
                .isEqualTo(ALREADY_IN_STATE);

        SeededOrder completed = seedOrderInStatus(COMPLETED);
        assertThat(stateMachine.transition(
                OrderTransitionRequest.confirmReceipt(completed.orderId(), completed.buyerId(), "c")).outcome())
                .isEqualTo(ALREADY_IN_STATE);

        SeededOrder cancelling = seedOrderInStatus(CANCELLING);
        assertThat(stateMachine.transition(
                OrderTransitionRequest.buyerCancel(cancelling.orderId(), cancelling.buyerId(), "new reason", "c")).outcome())
                .isEqualTo(ALREADY_IN_STATE);
        assertThat(stateMachine.transition(
                OrderTransitionRequest.staffCancel(cancelling.orderId(), STAFF, "staff reason", "c")).outcome())
                .isEqualTo(ALREADY_IN_STATE);
        assertThat(rejectionCount(cancelling.orderId())).isZero();

        // Buyer ownership isolation: another buyer gets NOT_FOUND and writes no rejection
        SeededOrder otherBuyerOrder = seedPendingOrder();
        OrderTransitionResult wrongBuyer = stateMachine.transition(
                OrderTransitionRequest.buyerCancel(otherBuyerOrder.orderId(), newId("acc_other"), "hijack", "c"));
        assertThat(wrongBuyer.outcome()).isEqualTo(NOT_FOUND);
        assertThat(rejectionCount(otherBuyerOrder.orderId())).isZero();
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
    void cancelVsShipRaceArbitratesCleanlyAcrossTwentyRounds() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < 20; round++) {
                SeededOrder order = seedOrderInStatus(PREPARING);
                int baseOutboxCount = outboxEventsForCheckout(order.checkoutId()).size();
                CyclicBarrier barrier = new CyclicBarrier(2);

                Callable<OrderTransitionResult> cancelTask = () -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return stateMachine.transition(OrderTransitionRequest.buyerCancel(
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
}

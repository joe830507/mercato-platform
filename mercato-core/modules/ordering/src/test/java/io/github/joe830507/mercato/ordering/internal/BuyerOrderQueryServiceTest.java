package io.github.joe830507.mercato.ordering.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.BuyerOrderFilter;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.CursorPosition;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.RecipientRow;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.BuyerOrderDetail;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.BuyerOrderPage;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.CancelledBy;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.OrderItemAttributeView;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.RecipientView;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

/**
 * PostgreSQL 18.7 integration tests for {@link BuyerOrderQueryRepository}, {@link BuyerOrderQueryService},
 * and {@link BuyerOrderCursor} (OR4b).
 */
class BuyerOrderQueryServiceTest extends OrderingTestBase {

    private final BuyerOrderQueryRepository queryRepository = new BuyerOrderQueryRepository(DSL_CONTEXT);
    private final BuyerOrderQueryService buyerQueryService = new BuyerOrderQueryService(
            queryRepository, OBJECT_MAPPER, TRANSACTIONS);

    private record FullSeededOrder(String orderId, String orderNo, String checkoutId, String buyerId, Instant createdAt) {
    }

    private FullSeededOrder seedFullOrder(
            String buyerId,
            String orderId,
            Instant createdAt,
            OrderStatus targetStatus,
            boolean staffCancelled,
            int itemCount
    ) {
        String requestId = newId("crq");
        String checkoutId = newId("chk");
        String orderNo = nextOrderNo();
        Instant deadline = createdAt.plusSeconds(900);
        long subtotal = 64000L * itemCount;

        TX.executeWithoutResult(tx -> {
            JDBC.sql("""
                    INSERT INTO mercato_ordering.checkout_requests
                        (request_id, buyer_id, idempotency_key, content_hash, status, checkout_id,
                         result_status, result_body, created_at, updated_at)
                    VALUES (:requestId, :buyerId, :key, :hash, 'COMPLETED', :checkoutId,
                            201, CAST('{"ok":true}' AS jsonb), :now, :now)
                    """)
                    .param("requestId", requestId)
                    .param("buyerId", buyerId)
                    .param("key", newId("idem"))
                    .param("hash", VALID_HASH)
                    .param("checkoutId", checkoutId)
                    .param("now", createdAt.atOffset(ZoneOffset.UTC))
                    .update();

            JDBC.sql("""
                    INSERT INTO mercato_ordering.checkout_sessions
                        (checkout_id, request_id, status, items, currency,
                         subtotal_minor, shipping_fee_minor, discount_amount_minor, total_amount_minor,
                         payment_deadline_at, created_at, updated_at)
                    VALUES (:checkoutId, :requestId, 'ORDERED', CAST('[{"skuId":"sku_1"}]' AS jsonb), 'TWD',
                            :subtotal, 0, 0, :subtotal, :deadline, :now, :now)
                    """)
                    .param("checkoutId", checkoutId)
                    .param("requestId", requestId)
                    .param("subtotal", subtotal)
                    .param("deadline", deadline.atOffset(ZoneOffset.UTC))
                    .param("now", createdAt.atOffset(ZoneOffset.UTC))
                    .update();

            JDBC.sql("""
                    INSERT INTO mercato_ordering.orders
                        (order_id, order_no, checkout_id, buyer_id, seller_id, status, version,
                         currency, subtotal_minor, shipping_fee_minor, discount_amount_minor, total_amount_minor,
                         payment_deadline_at, created_at, updated_at)
                    VALUES (:orderId, :orderNo, :checkoutId, :buyerId, :sellerId, 'PENDING_PAYMENT', 1,
                            'TWD', :subtotal, 0, 0, :subtotal, :deadline, :now, :now)
                    """)
                    .param("orderId", orderId)
                    .param("orderNo", orderNo)
                    .param("checkoutId", checkoutId)
                    .param("buyerId", buyerId)
                    .param("sellerId", SELLER)
                    .param("subtotal", subtotal)
                    .param("deadline", deadline.atOffset(ZoneOffset.UTC))
                    .param("now", createdAt.atOffset(ZoneOffset.UTC))
                    .update();

            for (int i = 1; i <= itemCount; i++) {
                JDBC.sql("""
                        INSERT INTO mercato_ordering.order_items
                            (order_id, sku_id, line_no, product_id, product_title, spec_name,
                             attributes, unit_price_minor, quantity, subtotal_minor)
                        VALUES (:orderId, :skuId, :lineNo, :productId, :title, :spec,
                                CAST(:attrs AS jsonb), 64000, 1, 64000)
                        """)
                        .param("orderId", orderId)
                        .param("skuId", "sku_item_" + i)
                        .param("lineNo", (short) i)
                        .param("productId", "prd_item_" + i)
                        .param("title", "Product " + i)
                        .param("spec", "Spec " + i)
                        .param("attrs", "[{\"name\":\"Color\",\"value\":\"Black-" + i + "\"}]")
                        .update();
            }

            JDBC.sql("""
                    INSERT INTO mercato_ordering.order_recipients
                        (order_id, recipient_name, phone, address, created_at)
                    VALUES (:orderId, '王小明', '0912345678', '台北市測試區範例路100號', :now)
                    """)
                    .param("orderId", orderId)
                    .param("now", createdAt.atOffset(ZoneOffset.UTC))
                    .update();

            stateMachine.recordCreationHistory(orderId, buyerId, "corr-" + orderId, createdAt);
        });

        String corr = "corr-tr-" + orderId;
        clock.set(createdAt.plusSeconds(10));
        switch (targetStatus) {
            case PENDING_PAYMENT -> { }
            case CANCELLED -> {
                assertThat(stateMachine.transition(
                        OrderTransitionRequest.buyerCancel(orderId, buyerId, "Bought wrong spec", corr))
                        .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
            }
            case CANCELLING -> {
                setSettledPaymentId(checkoutId, newId("pay"));
                assertThat(stateMachine.transition(
                        OrderTransitionRequest.paymentConfirmed(orderId, clock.instant(), corr, null))
                        .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
                clock.advanceMillis(1000);
                if (staffCancelled) {
                    assertThat(stateMachine.transition(
                            OrderTransitionRequest.staffCancel(orderId, STAFF, "Internal defect note", corr))
                            .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
                } else {
                    assertThat(stateMachine.transition(
                            OrderTransitionRequest.buyerCancel(orderId, buyerId, "Changed my mind", corr))
                            .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
                }
            }
            case SHIPPED, DELIVERED, COMPLETED, PAID, PREPARING -> {
                setSettledPaymentId(checkoutId, newId("pay"));
                assertThat(stateMachine.transition(
                        OrderTransitionRequest.paymentConfirmed(orderId, clock.instant(), corr, null))
                        .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
                if (targetStatus == OrderStatus.PAID) {
                    break;
                }
                clock.advanceMillis(1000);
                assertThat(stateMachine.transition(OrderTransitionRequest.accept(orderId, STAFF, corr))
                        .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
                if (targetStatus == OrderStatus.PREPARING) {
                    break;
                }
                clock.advanceMillis(1000);
                assertThat(stateMachine.transition(
                        OrderTransitionRequest.ship(orderId, STAFF, "TCAT", "TRK-998877", corr))
                        .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
                if (targetStatus == OrderStatus.SHIPPED) {
                    break;
                }
                clock.advanceMillis(1000);
                assertThat(stateMachine.transition(OrderTransitionRequest.deliver(orderId, STAFF, corr))
                        .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
                if (targetStatus == OrderStatus.DELIVERED) {
                    break;
                }
                clock.advanceMillis(1000);
                assertThat(stateMachine.transition(OrderTransitionRequest.confirmReceipt(orderId, buyerId, corr))
                        .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
            }
            case EXPIRED -> {
                clock.set(deadline);
                assertThat(stateMachine.transition(OrderTransitionRequest.paymentTimeout(orderId, corr))
                        .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
            }
        }

        return new FullSeededOrder(orderId, orderNo, checkoutId, buyerId, createdAt);
    }

    @Test
    void listsBuyerOrdersInDescendingOrderWithCursorPaginationAndFirstItemSummary() {
        String buyerId = newId("acc_buyer");
        Instant t1 = Instant.parse("2027-01-02T01:00:00.000000Z");
        Instant t2 = Instant.parse("2027-01-02T02:00:00.000000Z");

        // Tie on t2 to verify secondary sort by order_id DESC
        FullSeededOrder oldest = seedFullOrder(buyerId, "ord_001_" + newId("a"), t1, OrderStatus.PENDING_PAYMENT, false, 3);
        FullSeededOrder tieLow = seedFullOrder(buyerId, "ord_002_a_" + newId("b"), t2, OrderStatus.PAID, false, 2);
        FullSeededOrder tieHigh = seedFullOrder(buyerId, "ord_002_z_" + newId("c"), t2, OrderStatus.SHIPPED, false, 1);

        BuyerOrderFilter noFilter = new BuyerOrderFilter(null, null);
        List<String> collected = new ArrayList<>();

        BuyerOrderPage page1 = buyerQueryService.listOrders(buyerId, noFilter, null, 2);
        assertThat(page1.hasMore()).isTrue();
        assertThat(page1.nextCursor()).isNotBlank();
        assertThat(page1.items()).hasSize(2);
        assertThat(page1.items().get(0).orderId()).isEqualTo(tieHigh.orderId());
        assertThat(page1.items().get(0).distinctSkuCount()).isEqualTo(1);
        assertThat(page1.items().get(0).firstItem().skuId()).isEqualTo("sku_item_1");
        assertThat(page1.items().get(0).firstItem().attributes())
                .containsExactly(new OrderItemAttributeView("Color", "Black-1"));
        assertThat(page1.items().get(1).orderId()).isEqualTo(tieLow.orderId());
        assertThat(page1.items().get(1).distinctSkuCount()).isEqualTo(2);
        collected.addAll(page1.items().stream().map(BuyerOrderResponses.BuyerOrderSummary::orderId).toList());

        CursorPosition pos = BuyerOrderCursor.decode(page1.nextCursor(), buyerId, noFilter);
        BuyerOrderPage page2 = buyerQueryService.listOrders(buyerId, noFilter, pos, 2);
        assertThat(page2.hasMore()).isFalse();
        assertThat(page2.nextCursor()).isNull();
        assertThat(page2.items()).hasSize(1);
        assertThat(page2.items().get(0).orderId()).isEqualTo(oldest.orderId());
        assertThat(page2.items().get(0).distinctSkuCount()).isEqualTo(3);
        assertThat(page2.items().get(0).firstItem().skuId()).isEqualTo("sku_item_1");
        collected.add(page2.items().get(0).orderId());

        assertThat(collected).containsExactly(tieHigh.orderId(), tieLow.orderId(), oldest.orderId());
    }

    @Test
    void filtersByStatusAndExactOrderNoAndEnforcesCrossAccountIsolation() {
        String buyerA = newId("acc_buyer");
        String buyerB = newId("acc_buyer");
        Instant now = Instant.parse("2027-01-02T03:00:00Z");

        FullSeededOrder orderA1 = seedFullOrder(buyerA, newId("ord"), now, OrderStatus.PENDING_PAYMENT, false, 1);
        FullSeededOrder orderA2 = seedFullOrder(buyerA, newId("ord"), now.plusSeconds(10), OrderStatus.PAID, false, 1);
        seedFullOrder(buyerB, newId("ord"), now.plusSeconds(20), OrderStatus.PAID, false, 1);

        // Status filter only returns Buyer A's PAID order
        BuyerOrderPage paidPage = buyerQueryService.listOrders(buyerA, new BuyerOrderFilter(OrderStatus.PAID, null), null, 20);
        assertThat(paidPage.items()).extracting(BuyerOrderResponses.BuyerOrderSummary::orderId)
                .containsExactly(orderA2.orderId());

        // Exact orderNo match
        BuyerOrderPage exactPage = buyerQueryService.listOrders(buyerA, new BuyerOrderFilter(null, orderA1.orderNo()), null, 20);
        assertThat(exactPage.items()).extracting(BuyerOrderResponses.BuyerOrderSummary::orderId)
                .containsExactly(orderA1.orderId());

        // Prefix orderNo returns empty page (no fuzzy/prefix search)
        String prefix = orderA1.orderNo().substring(0, 12);
        BuyerOrderPage prefixPage = buyerQueryService.listOrders(buyerA, new BuyerOrderFilter(null, prefix), null, 20);
        assertThat(prefixPage.items()).isEmpty();
        assertThat(prefixPage.hasMore()).isFalse();
        assertThat(prefixPage.nextCursor()).isNull();

        // Cross-account isolation: Buyer B querying Buyer A's orderNo gets empty list, and detail throws 404
        BuyerOrderPage crossList = buyerQueryService.listOrders(buyerB, new BuyerOrderFilter(null, orderA1.orderNo()), null, 20);
        assertThat(crossList.items()).isEmpty();

        assertThatThrownBy(() -> buyerQueryService.getOrder(buyerB, orderA1.orderId()))
                .isInstanceOf(BuyerOrderProblem.class)
                .satisfies(ex -> {
                    BuyerOrderProblem p = (BuyerOrderProblem) ex;
                    assertThat(p.status()).isEqualTo(HttpStatus.NOT_FOUND);
                    assertThat(p.code()).isEqualTo("NOT_FOUND");
                });
    }

    @Test
    void returnsCompleteBuyerDetailWithRecipientShipmentHistoryAndCancellationRules() {
        String buyerId = newId("acc_buyer");
        Instant now = Instant.parse("2027-01-02T04:00:00Z");

        FullSeededOrder shipped = seedFullOrder(buyerId, newId("ord"), now, OrderStatus.SHIPPED, false, 2);
        BuyerOrderDetail shippedDetail = buyerQueryService.getOrder(buyerId, shipped.orderId());

        assertThat(shippedDetail.orderId()).isEqualTo(shipped.orderId());
        assertThat(shippedDetail.orderNo()).isEqualTo(shipped.orderNo());
        assertThat(shippedDetail.checkoutId()).isEqualTo(shipped.checkoutId());
        assertThat(shippedDetail.status()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(shippedDetail.totalAmountMinor()).isEqualTo(128000L);
        assertThat(shippedDetail.paymentDeadlineAt()).isEqualTo(now.plusSeconds(900));
        assertThat(shippedDetail.paidAt()).isNotNull();
        assertThat(shippedDetail.shippedAt()).isNotNull();
        assertThat(shippedDetail.deliveredAt()).isNull();
        assertThat(shippedDetail.completedAt()).isNull();
        assertThat(shippedDetail.items()).hasSize(2);
        assertThat(shippedDetail.items().get(0).skuId()).isEqualTo("sku_item_1");
        assertThat(shippedDetail.items().get(1).skuId()).isEqualTo("sku_item_2");
        assertThat(shippedDetail.recipient().name()).isEqualTo("王小明");
        assertThat(shippedDetail.recipient().phone()).isEqualTo("0912345678");
        assertThat(shippedDetail.recipient().address()).isEqualTo("台北市測試區範例路100號");
        assertThat(shippedDetail.shipment()).isNotNull();
        assertThat(shippedDetail.shipment().carrier()).isEqualTo("TCAT");
        assertThat(shippedDetail.shipment().trackingNumber()).isEqualTo("TRK-998877");
        assertThat(shippedDetail.history()).extracting(BuyerOrderResponses.BuyerOrderHistoryEntry::status)
                .containsExactly(OrderStatus.PENDING_PAYMENT, OrderStatus.PAID, OrderStatus.PREPARING, OrderStatus.SHIPPED);
        assertThat(shippedDetail.cancellation()).isNull();

        // Buyer cancellation exposes BUYER + buyer's own reason
        FullSeededOrder buyerCancelled = seedFullOrder(buyerId, newId("ord"), now.plusSeconds(60), OrderStatus.CANCELLED, false, 1);
        BuyerOrderDetail buyerCancelDetail = buyerQueryService.getOrder(buyerId, buyerCancelled.orderId());
        assertThat(buyerCancelDetail.shipment()).isNull();
        assertThat(buyerCancelDetail.cancellation()).isNotNull();
        assertThat(buyerCancelDetail.cancellation().cancelledBy()).isEqualTo(CancelledBy.BUYER);
        assertThat(buyerCancelDetail.cancellation().reason()).isEqualTo("Bought wrong spec");

        // Staff cancellation exposes PLATFORM with reason = null (never exposes staff reason or staff ID)
        FullSeededOrder staffCancelled = seedFullOrder(buyerId, newId("ord"), now.plusSeconds(120), OrderStatus.CANCELLING, true, 1);
        BuyerOrderDetail staffCancelDetail = buyerQueryService.getOrder(buyerId, staffCancelled.orderId());
        assertThat(staffCancelDetail.cancellation()).isNotNull();
        assertThat(staffCancelDetail.cancellation().cancelledBy()).isEqualTo(CancelledBy.PLATFORM);
        assertThat(staffCancelDetail.cancellation().reason()).isNull();
    }

    @Test
    void rejectsTamperedOrMismatchedCursorWithoutEchoingInput() {
        String buyerA = newId("acc_buyer");
        String buyerB = newId("acc_buyer");
        BuyerOrderFilter filter1 = new BuyerOrderFilter(OrderStatus.PAID, null);
        BuyerOrderFilter filter2 = new BuyerOrderFilter(OrderStatus.SHIPPED, null);
        String cursor = BuyerOrderCursor.encode(new CursorPosition(BASE_TIME, "ord_123"), buyerA, filter1);

        // Changed filter
        assertThatThrownBy(() -> BuyerOrderCursor.decode(cursor, buyerA, filter2))
                .isInstanceOf(BuyerOrderProblem.class)
                .satisfies(ex -> {
                    BuyerOrderProblem p = (BuyerOrderProblem) ex;
                    assertThat(p.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(p.code()).isEqualTo("INVALID_REQUEST");
                    assertThat(p.getMessage()).doesNotContain(cursor);
                });

        // Different buyer
        assertThatThrownBy(() -> BuyerOrderCursor.decode(cursor, buyerB, filter1))
                .isInstanceOf(BuyerOrderProblem.class);

        // Malformed / tampered cursor
        assertThatThrownBy(() -> BuyerOrderCursor.decode("not-a-valid-cursor!!!", buyerA, filter1))
                .isInstanceOf(BuyerOrderProblem.class)
                .satisfies(ex -> assertThat(ex.getMessage()).doesNotContain("not-a-valid-cursor"));
    }

    @Test
    void recipientRecordsRedactPiiInToString() {
        RecipientView view = new RecipientView("機密姓名", "0987654321", "台北市測試區機密路999號");
        RecipientRow row = new RecipientRow("機密姓名", "0987654321", "台北市測試區機密路999號");

        assertThat(view.toString())
                .doesNotContain("機密姓名")
                .doesNotContain("0987654321")
                .doesNotContain("機密路999號");
        assertThat(row.toString())
                .doesNotContain("機密姓名")
                .doesNotContain("0987654321")
                .doesNotContain("機密路999號");
    }

    @Test
    void getOrderReadsConsistentRepeatableReadSnapshotAcrossConcurrentTransition() {
        String buyerId = newId("acc_buyer");
        Instant now = Instant.parse("2027-01-02T05:00:00Z");
        FullSeededOrder order = seedFullOrder(buyerId, newId("ord"), now, OrderStatus.PENDING_PAYMENT, false, 1);

        AtomicBoolean mutatedConcurrently = new AtomicBoolean(false);
        BuyerOrderQueryRepository concurrentHookRepo = new BuyerOrderQueryRepository(DSL_CONTEXT) {
            @Override
            List<StatusHistoryRow> findOrderStatusHistory(String orderId) {
                if (mutatedConcurrently.compareAndSet(false, true)) {
                    // Commit a status transition on a separate connection after orders row was already read
                    CompletableFuture.runAsync(() -> {
                        OrderTransitionResult result = stateMachine.transition(
                                OrderTransitionRequest.buyerCancel(
                                        orderId, buyerId, "Concurrent cancel during detail read", "corr-concurrent"));
                        assertThat(result.outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
                    }).join();
                }
                return super.findOrderStatusHistory(orderId);
            }
        };
        BuyerOrderQueryService hookedService = new BuyerOrderQueryService(
                concurrentHookRepo, OBJECT_MAPPER, TRANSACTIONS);

        // Snapshot taken on first query (findBuyerOrder) stays consistent for findOrderStatusHistory
        BuyerOrderDetail snapshot = hookedService.getOrder(buyerId, order.orderId());
        assertThat(mutatedConcurrently).isTrue();
        assertThat(snapshot.status()).isEqualTo(OrderStatus.PENDING_PAYMENT);
        assertThat(snapshot.history()).extracting(BuyerOrderResponses.BuyerOrderHistoryEntry::status)
                .containsExactly(OrderStatus.PENDING_PAYMENT);
        assertThat(snapshot.cancellation()).isNull();

        // A subsequent read observes the committed cancellation consistently
        BuyerOrderDetail afterCommit = buyerQueryService.getOrder(buyerId, order.orderId());
        assertThat(afterCommit.status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(afterCommit.history()).extracting(BuyerOrderResponses.BuyerOrderHistoryEntry::status)
                .containsExactly(OrderStatus.PENDING_PAYMENT, OrderStatus.CANCELLED);
        assertThat(afterCommit.cancellation()).isNotNull();
        assertThat(afterCommit.cancellation().cancelledBy()).isEqualTo(CancelledBy.BUYER);
    }
}

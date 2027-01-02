package io.github.joe830507.mercato.ordering.internal;

import static io.github.joe830507.mercato.ordering.internal.jooq.Tables.ORDERS;
import static io.github.joe830507.mercato.ordering.internal.jooq.Tables.ORDER_ITEMS;
import static io.github.joe830507.mercato.ordering.internal.jooq.Tables.ORDER_RECIPIENTS;
import static io.github.joe830507.mercato.ordering.internal.jooq.Tables.ORDER_STATUS_HISTORY;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.JSONB;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

/**
 * Dedicated read-only jOOQ repository for buyer order list and detail queries (OR4b).
 *
 * <p>Kept separate from {@link OrderRepository} to avoid merge conflicts with checkout (OR4a).
 * Enforces cross-account isolation directly in SQL {@code WHERE buyer_id = :buyerId},
 * reads recipient snapshots exclusively from {@code order_recipients}, and never uses SQL {@code NOW()}.
 */
@Repository
class BuyerOrderQueryRepository {

    private final DSLContext dsl;

    BuyerOrderQueryRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    record BuyerOrderFilter(OrderStatus status, String orderNo) {
    }

    record CursorPosition(Instant createdAt, String orderId) {
    }

    record BuyerOrderSummaryRow(
            String orderId,
            String orderNo,
            OrderStatus status,
            String currency,
            long totalAmountMinor,
            Instant createdAt,
            Instant paymentDeadlineAt
    ) {
    }

    record BuyerOrderDetailRow(
            String orderId,
            String orderNo,
            String checkoutId,
            OrderStatus status,
            String currency,
            long subtotalMinor,
            long shippingFeeMinor,
            long discountAmountMinor,
            long totalAmountMinor,
            Instant createdAt,
            Instant paymentDeadlineAt,
            Instant paidAt,
            Instant shippedAt,
            Instant deliveredAt,
            Instant completedAt,
            String carrier,
            String trackingNumber
    ) {
    }

    record OrderItemRow(
            String orderId,
            String skuId,
            String productId,
            String productTitle,
            String specName,
            String attributesJson,
            long unitPriceMinor,
            int quantity,
            long subtotalMinor
    ) {
    }

    /** Internal recipient projection; overrides {@link #toString()} to prevent PII leakage in logs. */
    record RecipientRow(String name, String phone, String address) {
        @Override
        public String toString() {
            return "RecipientRow[redacted]";
        }
    }

    record StatusHistoryRow(
            OrderStatus toStatus,
            OrderTrigger trigger,
            OrderActorType actorType,
            String reason,
            Instant occurredAt
    ) {
    }

    /** Bounds single-statement query execution time (docs/design/ordering.md Section 9). */
    void limitQueryWait() {
        dsl.fetch("SELECT set_config('statement_timeout', '5s', true)");
    }

    /**
     * Lists orders owned by {@code buyerId} ordered by {@code (created_at DESC, order_id DESC)},
     * backed by {@code idx_orders_buyer}. Never reads {@code order_recipients}.
     */
    List<BuyerOrderSummaryRow> listBuyerOrders(
            String buyerId,
            BuyerOrderFilter filter,
            CursorPosition after,
            int limit
    ) {
        Condition condition = ORDERS.BUYER_ID.eq(buyerId);
        if (filter.status() != null) {
            condition = condition.and(ORDERS.STATUS.eq(filter.status().name()));
        }
        if (filter.orderNo() != null) {
            condition = condition.and(ORDERS.ORDER_NO.eq(filter.orderNo()));
        }
        if (after != null) {
            condition = condition.and(
                    DSL.row(ORDERS.CREATED_AT, ORDERS.ORDER_ID).lt(after.createdAt(), after.orderId()));
        }

        return dsl.select(
                        ORDERS.ORDER_ID,
                        ORDERS.ORDER_NO,
                        ORDERS.STATUS,
                        ORDERS.CURRENCY,
                        ORDERS.TOTAL_AMOUNT_MINOR,
                        ORDERS.CREATED_AT,
                        ORDERS.PAYMENT_DEADLINE_AT)
                .from(ORDERS)
                .where(condition)
                .orderBy(ORDERS.CREATED_AT.desc(), ORDERS.ORDER_ID.desc())
                .limit(limit)
                .fetch(r -> new BuyerOrderSummaryRow(
                        r.get(ORDERS.ORDER_ID),
                        r.get(ORDERS.ORDER_NO),
                        OrderStatus.valueOf(r.get(ORDERS.STATUS)),
                        r.get(ORDERS.CURRENCY),
                        r.get(ORDERS.TOTAL_AMOUNT_MINOR),
                        r.get(ORDERS.CREATED_AT),
                        r.get(ORDERS.PAYMENT_DEADLINE_AT)));
    }

    /** Batch-reads distinct SKU count per order for a page of orders. */
    Map<String, Integer> findDistinctSkuCounts(List<String> orderIds) {
        if (orderIds.isEmpty()) {
            return Map.of();
        }
        return dsl.select(ORDER_ITEMS.ORDER_ID, DSL.count())
                .from(ORDER_ITEMS)
                .where(ORDER_ITEMS.ORDER_ID.in(orderIds))
                .groupBy(ORDER_ITEMS.ORDER_ID)
                .fetchMap(ORDER_ITEMS.ORDER_ID, r -> r.get(1, Integer.class));
    }

    /** Batch-reads the first item (lowest {@code line_no}) for each order in a page. */
    Map<String, OrderItemRow> findFirstItems(List<String> orderIds) {
        if (orderIds.isEmpty()) {
            return Map.of();
        }
        return dsl.select(
                        ORDER_ITEMS.ORDER_ID,
                        ORDER_ITEMS.SKU_ID,
                        ORDER_ITEMS.PRODUCT_ID,
                        ORDER_ITEMS.PRODUCT_TITLE,
                        ORDER_ITEMS.SPEC_NAME,
                        ORDER_ITEMS.ATTRIBUTES,
                        ORDER_ITEMS.UNIT_PRICE_MINOR,
                        ORDER_ITEMS.QUANTITY,
                        ORDER_ITEMS.SUBTOTAL_MINOR)
                .distinctOn(ORDER_ITEMS.ORDER_ID)
                .from(ORDER_ITEMS)
                .where(ORDER_ITEMS.ORDER_ID.in(orderIds))
                .orderBy(ORDER_ITEMS.ORDER_ID.asc(), ORDER_ITEMS.LINE_NO.asc())
                .fetchMap(ORDER_ITEMS.ORDER_ID, BuyerOrderQueryRepository::toItemRow);
    }

    /**
     * Reads a single order owned by {@code buyerId}.
     * Cross-account isolation is enforced in SQL: another buyer's order returns {@link Optional#empty()}.
     */
    Optional<BuyerOrderDetailRow> findBuyerOrder(String buyerId, String orderId) {
        return dsl.select(
                        ORDERS.ORDER_ID,
                        ORDERS.ORDER_NO,
                        ORDERS.CHECKOUT_ID,
                        ORDERS.STATUS,
                        ORDERS.CURRENCY,
                        ORDERS.SUBTOTAL_MINOR,
                        ORDERS.SHIPPING_FEE_MINOR,
                        ORDERS.DISCOUNT_AMOUNT_MINOR,
                        ORDERS.TOTAL_AMOUNT_MINOR,
                        ORDERS.CREATED_AT,
                        ORDERS.PAYMENT_DEADLINE_AT,
                        ORDERS.PAID_AT,
                        ORDERS.SHIPPED_AT,
                        ORDERS.DELIVERED_AT,
                        ORDERS.COMPLETED_AT,
                        ORDERS.CARRIER,
                        ORDERS.TRACKING_NUMBER)
                .from(ORDERS)
                .where(ORDERS.ORDER_ID.eq(orderId))
                .and(ORDERS.BUYER_ID.eq(buyerId))
                .fetchOptional(r -> new BuyerOrderDetailRow(
                        r.get(ORDERS.ORDER_ID),
                        r.get(ORDERS.ORDER_NO),
                        r.get(ORDERS.CHECKOUT_ID),
                        OrderStatus.valueOf(r.get(ORDERS.STATUS)),
                        r.get(ORDERS.CURRENCY),
                        r.get(ORDERS.SUBTOTAL_MINOR),
                        r.get(ORDERS.SHIPPING_FEE_MINOR),
                        r.get(ORDERS.DISCOUNT_AMOUNT_MINOR),
                        r.get(ORDERS.TOTAL_AMOUNT_MINOR),
                        r.get(ORDERS.CREATED_AT),
                        r.get(ORDERS.PAYMENT_DEADLINE_AT),
                        r.get(ORDERS.PAID_AT),
                        r.get(ORDERS.SHIPPED_AT),
                        r.get(ORDERS.DELIVERED_AT),
                        r.get(ORDERS.COMPLETED_AT),
                        r.get(ORDERS.CARRIER),
                        r.get(ORDERS.TRACKING_NUMBER)));
    }

    List<OrderItemRow> findOrderItems(String orderId) {
        return dsl.select(
                        ORDER_ITEMS.ORDER_ID,
                        ORDER_ITEMS.SKU_ID,
                        ORDER_ITEMS.PRODUCT_ID,
                        ORDER_ITEMS.PRODUCT_TITLE,
                        ORDER_ITEMS.SPEC_NAME,
                        ORDER_ITEMS.ATTRIBUTES,
                        ORDER_ITEMS.UNIT_PRICE_MINOR,
                        ORDER_ITEMS.QUANTITY,
                        ORDER_ITEMS.SUBTOTAL_MINOR)
                .from(ORDER_ITEMS)
                .where(ORDER_ITEMS.ORDER_ID.eq(orderId))
                .orderBy(ORDER_ITEMS.LINE_NO.asc())
                .fetch(BuyerOrderQueryRepository::toItemRow);
    }

    /** Reads recipient information exclusively from {@code order_recipients}. */
    Optional<RecipientRow> findOrderRecipient(String orderId) {
        return dsl.select(
                        ORDER_RECIPIENTS.RECIPIENT_NAME,
                        ORDER_RECIPIENTS.PHONE,
                        ORDER_RECIPIENTS.ADDRESS)
                .from(ORDER_RECIPIENTS)
                .where(ORDER_RECIPIENTS.ORDER_ID.eq(orderId))
                .fetchOptional(r -> new RecipientRow(
                        r.get(ORDER_RECIPIENTS.RECIPIENT_NAME),
                        r.get(ORDER_RECIPIENTS.PHONE),
                        r.get(ORDER_RECIPIENTS.ADDRESS)));
    }

    List<StatusHistoryRow> findOrderStatusHistory(String orderId) {
        return dsl.select(
                        ORDER_STATUS_HISTORY.TO_STATUS,
                        ORDER_STATUS_HISTORY.TRIGGER_CODE,
                        ORDER_STATUS_HISTORY.ACTOR_TYPE,
                        ORDER_STATUS_HISTORY.REASON,
                        ORDER_STATUS_HISTORY.OCCURRED_AT)
                .from(ORDER_STATUS_HISTORY)
                .where(ORDER_STATUS_HISTORY.ORDER_ID.eq(orderId))
                .orderBy(ORDER_STATUS_HISTORY.ORDER_VERSION.asc())
                .fetch(r -> new StatusHistoryRow(
                        OrderStatus.valueOf(r.get(ORDER_STATUS_HISTORY.TO_STATUS)),
                        OrderTrigger.valueOf(r.get(ORDER_STATUS_HISTORY.TRIGGER_CODE)),
                        OrderActorType.valueOf(r.get(ORDER_STATUS_HISTORY.ACTOR_TYPE)),
                        r.get(ORDER_STATUS_HISTORY.REASON),
                        r.get(ORDER_STATUS_HISTORY.OCCURRED_AT)));
    }

    private static OrderItemRow toItemRow(org.jooq.Record r) {
        JSONB attrs = r.get(ORDER_ITEMS.ATTRIBUTES);
        return new OrderItemRow(
                r.get(ORDER_ITEMS.ORDER_ID),
                r.get(ORDER_ITEMS.SKU_ID),
                r.get(ORDER_ITEMS.PRODUCT_ID),
                r.get(ORDER_ITEMS.PRODUCT_TITLE),
                r.get(ORDER_ITEMS.SPEC_NAME),
                attrs == null ? "[]" : attrs.data(),
                r.get(ORDER_ITEMS.UNIT_PRICE_MINOR),
                r.get(ORDER_ITEMS.QUANTITY),
                r.get(ORDER_ITEMS.SUBTOTAL_MINOR));
    }
}

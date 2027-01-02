package io.github.joe830507.mercato.ordering.internal;

import static io.github.joe830507.mercato.ordering.internal.jooq.Tables.CHECKOUT_SESSIONS;
import static io.github.joe830507.mercato.ordering.internal.jooq.Tables.ORDERS;
import static io.github.joe830507.mercato.ordering.internal.jooq.Tables.ORDER_STATUS_HISTORY;
import static io.github.joe830507.mercato.ordering.internal.jooq.Tables.ORDER_TRANSITION_REJECTIONS;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.Record;
import org.jooq.SelectForUpdateStep;
import org.jooq.UpdateSetMoreStep;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

/**
 * jOOQ data access for {@code mercato_ordering} (docs/design/ordering.md Sections 2, 3, 6, 7, 9).
 * Never uses SQL {@code NOW()} or {@code CURRENT_TIMESTAMP}; all timestamps come from the caller's {@code Clock}.
 */
@Repository
class OrderRepository {

    private final DSLContext dsl;

    OrderRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    /** Projection for {@code ordering.api.findCheckoutForPayment}; reads no PII or item rows. */
    record OrderPaymentRow(
            String checkoutId,
            String buyerId,
            long totalAmountMinor,
            String currency,
            Instant paymentDeadlineAt,
            OrderStatus status
    ) {
    }

    /** Locked order row used by {@link OrderStateMachine} for CAS transitions. */
    record LockedOrder(
            String orderNo,
            Instant createdAt,
            String orderId,
            String checkoutId,
            String buyerId,
            String sellerId,
            OrderStatus status,
            long version,
            String currency,
            long totalAmountMinor,
            Instant paymentDeadlineAt,
            String carrier,
            String trackingNumber,
            Instant paidAt,
            Instant shippedAt,
            Instant deliveredAt,
            Instant completedAt,
            Instant updatedAt
    ) {
    }

    /** Keyset pagination cursor for {@code idx_orders_payment_due}. */
    record PaymentDueCandidate(String orderId, Instant paymentDeadlineAt) {
    }

    /**
     * Bounds lock wait, statement time and transaction time for write transactions
     * (docs/design/ordering.md Section 9).
     */
    void limitWaits() {
        dsl.fetch("""
                SELECT set_config('lock_timeout', '3s', true),
                       set_config('statement_timeout', '5s', true),
                       set_config('transaction_timeout', '10s', true)
                """);
    }

    /** Bounds single-statement query time (docs/design/ordering.md Section 9). */
    void limitQueryWait() {
        dsl.fetch("SELECT set_config('statement_timeout', '5s', true)");
    }

    Map<String, OrderStatus> findStatuses(Collection<String> checkoutIds) {
        return dsl.select(ORDERS.CHECKOUT_ID, ORDERS.STATUS)
                .from(ORDERS)
                .where(ORDERS.CHECKOUT_ID.in(checkoutIds))
                .fetchMap(ORDERS.CHECKOUT_ID, row -> OrderStatus.valueOf(row.get(ORDERS.STATUS)));
    }

    Optional<OrderPaymentRow> findOrderForPayment(String checkoutId) {
        return dsl.select(
                        ORDERS.CHECKOUT_ID,
                        ORDERS.BUYER_ID,
                        ORDERS.TOTAL_AMOUNT_MINOR,
                        ORDERS.CURRENCY,
                        ORDERS.PAYMENT_DEADLINE_AT,
                        ORDERS.STATUS)
                .from(ORDERS)
                .where(ORDERS.CHECKOUT_ID.eq(checkoutId))
                .fetchOptional(r -> new OrderPaymentRow(
                        r.get(ORDERS.CHECKOUT_ID),
                        r.get(ORDERS.BUYER_ID),
                        r.get(ORDERS.TOTAL_AMOUNT_MINOR),
                        r.get(ORDERS.CURRENCY),
                        r.get(ORDERS.PAYMENT_DEADLINE_AT),
                        OrderStatus.valueOf(r.get(ORDERS.STATUS))));
    }

    /**
     * Locks an order row with {@code SELECT ... FOR UPDATE} (or {@code FOR UPDATE SKIP LOCKED}).
     * When {@code buyerIdFilter} is non-null, restricts ownership in the SQL predicate.
     */
    Optional<LockedOrder> lockOrder(String orderId, String buyerIdFilter, boolean skipLocked) {
        Condition condition = ORDERS.ORDER_ID.eq(orderId);
        if (buyerIdFilter != null) {
            condition = condition.and(ORDERS.BUYER_ID.eq(buyerIdFilter));
        }
        SelectForUpdateStep<? extends Record> query = dsl.select(
                        ORDERS.ORDER_NO,
                        ORDERS.CREATED_AT,
                        ORDERS.ORDER_ID,
                        ORDERS.CHECKOUT_ID,
                        ORDERS.BUYER_ID,
                        ORDERS.SELLER_ID,
                        ORDERS.STATUS,
                        ORDERS.VERSION,
                        ORDERS.CURRENCY,
                        ORDERS.TOTAL_AMOUNT_MINOR,
                        ORDERS.PAYMENT_DEADLINE_AT,
                        ORDERS.CARRIER,
                        ORDERS.TRACKING_NUMBER,
                        ORDERS.PAID_AT,
                        ORDERS.SHIPPED_AT,
                        ORDERS.DELIVERED_AT,
                        ORDERS.COMPLETED_AT,
                        ORDERS.UPDATED_AT)
                .from(ORDERS)
                .where(condition);

        var lockedQuery = skipLocked ? query.forUpdate().skipLocked() : query.forUpdate();
        return lockedQuery.fetchOptional(r -> new LockedOrder(
                r.get(ORDERS.ORDER_NO),
                r.get(ORDERS.CREATED_AT),
                r.get(ORDERS.ORDER_ID),
                r.get(ORDERS.CHECKOUT_ID),
                r.get(ORDERS.BUYER_ID),
                r.get(ORDERS.SELLER_ID),
                OrderStatus.valueOf(r.get(ORDERS.STATUS)),
                r.get(ORDERS.VERSION),
                r.get(ORDERS.CURRENCY),
                r.get(ORDERS.TOTAL_AMOUNT_MINOR),
                r.get(ORDERS.PAYMENT_DEADLINE_AT),
                r.get(ORDERS.CARRIER),
                r.get(ORDERS.TRACKING_NUMBER),
                r.get(ORDERS.PAID_AT),
                r.get(ORDERS.SHIPPED_AT),
                r.get(ORDERS.DELIVERED_AT),
                r.get(ORDERS.COMPLETED_AT),
                r.get(ORDERS.UPDATED_AT)));
    }

    /**
     * Reads {@code checkout_sessions.settled_payment_id} without locking the session row
     * (docs/design/ordering.md Section 3.3: written in the same transaction as PAID).
     */
    Optional<String> findSettledPaymentId(String checkoutId) {
        return dsl.select(CHECKOUT_SESSIONS.SETTLED_PAYMENT_ID)
                .from(CHECKOUT_SESSIONS)
                .where(CHECKOUT_SESSIONS.CHECKOUT_ID.eq(checkoutId))
                .fetchOptional(CHECKOUT_SESSIONS.SETTLED_PAYMENT_ID);
    }

    /**
     * CAS update of {@code orders.status} and transition-specific columns.
     * Returns affected row count (must be 1).
     */
    int compareAndSwapStatus(
            String orderId,
            OrderStatus expectedStatus,
            OrderStatus targetStatus,
            Instant paidAt,
            String carrier,
            String trackingNumber,
            Instant shippedAt,
            Instant deliveredAt,
            Instant completedAt,
            Instant updatedAt
    ) {
        UpdateSetMoreStep<?> update = dsl.update(ORDERS)
                .set(ORDERS.STATUS, targetStatus.name())
                .set(ORDERS.VERSION, ORDERS.VERSION.plus(1L))
                .set(ORDERS.UPDATED_AT, updatedAt);

        if (paidAt != null) {
            update = update.set(ORDERS.PAID_AT, paidAt);
        }
        if (carrier != null) {
            update = update.set(ORDERS.CARRIER, carrier);
        }
        if (trackingNumber != null) {
            update = update.set(ORDERS.TRACKING_NUMBER, trackingNumber);
        }
        if (shippedAt != null) {
            update = update.set(ORDERS.SHIPPED_AT, shippedAt);
        }
        if (deliveredAt != null) {
            update = update.set(ORDERS.DELIVERED_AT, deliveredAt);
        }
        if (completedAt != null) {
            update = update.set(ORDERS.COMPLETED_AT, completedAt);
        }

        return update
                .where(ORDERS.ORDER_ID.eq(orderId))
                .and(ORDERS.STATUS.eq(expectedStatus.name()))
                .execute();
    }

    void insertStatusHistory(
            String orderId,
            long orderVersion,
            OrderStatus fromStatus,
            OrderStatus toStatus,
            OrderTrigger trigger,
            OrderActorType actorType,
            String actorId,
            String reason,
            String correlationId,
            Instant occurredAt
    ) {
        dsl.insertInto(ORDER_STATUS_HISTORY)
                .set(ORDER_STATUS_HISTORY.ORDER_ID, orderId)
                .set(ORDER_STATUS_HISTORY.ORDER_VERSION, orderVersion)
                .set(ORDER_STATUS_HISTORY.FROM_STATUS, fromStatus == null ? null : fromStatus.name())
                .set(ORDER_STATUS_HISTORY.TO_STATUS, toStatus.name())
                .set(ORDER_STATUS_HISTORY.TRIGGER_CODE, trigger.name())
                .set(ORDER_STATUS_HISTORY.ACTOR_TYPE, actorType.name())
                .set(ORDER_STATUS_HISTORY.ACTOR_ID, actorId)
                .set(ORDER_STATUS_HISTORY.REASON, reason)
                .set(ORDER_STATUS_HISTORY.CORRELATION_ID, correlationId)
                .set(ORDER_STATUS_HISTORY.OCCURRED_AT, occurredAt)
                .execute();
    }

    void insertTransitionRejection(
            String orderId,
            OrderStatus currentStatus,
            OrderTrigger trigger,
            OrderActorType actorType,
            String actorId,
            String correlationId,
            Instant occurredAt
    ) {
        dsl.insertInto(ORDER_TRANSITION_REJECTIONS)
                .set(ORDER_TRANSITION_REJECTIONS.ORDER_ID, orderId)
                .set(ORDER_TRANSITION_REJECTIONS.CURRENT_STATUS, currentStatus.name())
                .set(ORDER_TRANSITION_REJECTIONS.TRIGGER_CODE, trigger.name())
                .set(ORDER_TRANSITION_REJECTIONS.ACTOR_TYPE, actorType.name())
                .set(ORDER_TRANSITION_REJECTIONS.ACTOR_ID, actorId)
                .set(ORDER_TRANSITION_REJECTIONS.CORRELATION_ID, correlationId)
                .set(ORDER_TRANSITION_REJECTIONS.OCCURRED_AT, occurredAt)
                .execute();
    }

    /**
     * Keyset-paginated read of overdue {@code PENDING_PAYMENT} orders without locking,
     * backed by partial index {@code idx_orders_payment_due (payment_deadline_at, order_id)}.
     */
    List<PaymentDueCandidate> findPaymentDueCandidates(Instant now, PaymentDueCandidate after, int limit) {
        Condition cursor = after == null
                ? DSL.noCondition()
                : DSL.row(ORDERS.PAYMENT_DEADLINE_AT, ORDERS.ORDER_ID)
                        .gt(after.paymentDeadlineAt(), after.orderId());
        return dsl.select(ORDERS.ORDER_ID, ORDERS.PAYMENT_DEADLINE_AT)
                .from(ORDERS)
                .where(ORDERS.STATUS.eq(OrderStatus.PENDING_PAYMENT.name()))
                .and(ORDERS.PAYMENT_DEADLINE_AT.le(now))
                .and(cursor)
                .orderBy(ORDERS.PAYMENT_DEADLINE_AT.asc(), ORDERS.ORDER_ID.asc())
                .limit(limit)
                .fetch(r -> new PaymentDueCandidate(
                        r.get(ORDERS.ORDER_ID),
                        r.get(ORDERS.PAYMENT_DEADLINE_AT)));
    }

    record CompletionCandidate(String orderId, Instant deliveredAt) {
    }

    List<CompletionCandidate> findCompletionCandidates(Instant cutoff, CompletionCandidate after, int limit) {
        Condition cursor = after == null
                ? DSL.noCondition()
                : DSL.row(ORDERS.DELIVERED_AT, ORDERS.ORDER_ID)
                        .gt(after.deliveredAt(), after.orderId());
        return dsl.select(ORDERS.ORDER_ID, ORDERS.DELIVERED_AT)
                .from(ORDERS)
                .where(ORDERS.STATUS.eq(OrderStatus.DELIVERED.name()))
                .and(ORDERS.DELIVERED_AT.le(cutoff))
                .and(cursor)
                .orderBy(ORDERS.DELIVERED_AT.asc(), ORDERS.ORDER_ID.asc())
                .limit(limit)
                .fetch(r -> new CompletionCandidate(
                        r.get(ORDERS.ORDER_ID),
                        r.get(ORDERS.DELIVERED_AT)));
    }

    /**
     * Returns the oldest {@code payment_deadline_at} among {@code PENDING_PAYMENT} orders whose deadline
     * is at or before {@code now}, backed by partial index {@code idx_orders_payment_due}.
     */
    Optional<Instant> findOldestOverduePendingDeadline(Instant now) {
        return Optional.ofNullable(
                dsl.select(DSL.min(ORDERS.PAYMENT_DEADLINE_AT))
                        .from(ORDERS)
                        .where(ORDERS.STATUS.eq(OrderStatus.PENDING_PAYMENT.name()))
                        .and(ORDERS.PAYMENT_DEADLINE_AT.le(now))
                        .fetchOne(0, Instant.class));
    }
}

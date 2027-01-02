package io.github.joe830507.mercato.ordering.internal;

import static io.github.joe830507.mercato.ordering.internal.jooq.Tables.ORDERS;
import static io.github.joe830507.mercato.ordering.internal.jooq.Tables.ORDER_ITEMS;
import static io.github.joe830507.mercato.ordering.internal.jooq.Tables.ORDER_RECIPIENTS;
import static io.github.joe830507.mercato.ordering.internal.jooq.Tables.ORDER_STATUS_HISTORY;

import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.BuyerOrderFilter;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.CursorPosition;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.OrderItemView;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.RecipientView;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.ShipmentView;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.jooq.Condition;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 10)
class AdminOrderQueries {
    private final DSLContext dsl;
    private final BuyerOrderQueryRepository repository;
    private final BuyerOrderQueryService views;

    AdminOrderQueries(DSLContext dsl, BuyerOrderQueryRepository repository, BuyerOrderQueryService views) {
        this.dsl = dsl;
        this.repository = repository;
        this.views = views;
    }

    record MaskedRecipient(String name, String phone) {
        static MaskedRecipient mask(String name, String phone) {
            return new MaskedRecipient(maskName(name), phone.substring(0, 4) + "-***-" + phone.substring(7));
        }

        private static String maskName(String name) {
            if (name.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN)) {
                int length = name.codePointCount(0, name.length());
                String first = length < 2 ? "" : Character.toString(name.codePointAt(0));
                String last = length < 3 ? "" : Character.toString(name.codePointBefore(name.length()));
                return first + "○" + last;
            }
            return Arrays.stream(name.split("(?U)\\s+")).filter(word -> !word.isEmpty())
                    .map(word -> Character.toString(word.codePointAt(0)) + "***").collect(Collectors.joining(" "));
        }

        @Override
        public String toString() {
            return "MaskedRecipient[redacted]";
        }
    }

    record Summary(String orderId, String orderNo, String buyerId, String status, String currency,
                   long totalAmountMinor, Instant createdAt, Instant paymentDeadlineAt,
                   int distinctSkuCount, MaskedRecipient recipient) {
    }

    record Page(List<Summary> items, String nextCursor, boolean hasMore) {
    }

    Page list(BuyerOrderFilter filter, Instant from, Instant to, int size, String cursor) {
        String scope = "admin:" + from + ":" + to;
        Condition where = DSL.noCondition();
        if (filter.status() != null) {
            where = where.and(ORDERS.STATUS.eq(filter.status().name()));
        }
        if (filter.orderNo() != null) {
            where = where.and(ORDERS.ORDER_NO.eq(filter.orderNo()));
        }
        if (from != null) {
            where = where.and(ORDERS.CREATED_AT.ge(from));
        }
        if (to != null) {
            where = where.and(ORDERS.CREATED_AT.lt(to));
        }
        if (cursor != null && !cursor.isEmpty()) {
            var after = BuyerOrderCursor.decode(cursor, scope, filter);
            where = where.and(DSL.row(ORDERS.CREATED_AT, ORDERS.ORDER_ID).lt(after.createdAt(), after.orderId()));
        }

        repository.limitQueryWait();
        var count = DSL.field(DSL.selectCount().from(ORDER_ITEMS).where(ORDER_ITEMS.ORDER_ID.eq(ORDERS.ORDER_ID)));
        var found = dsl.select(ORDERS.ORDER_ID, ORDERS.ORDER_NO, ORDERS.BUYER_ID, ORDERS.STATUS,
                        ORDERS.CURRENCY, ORDERS.TOTAL_AMOUNT_MINOR, ORDERS.CREATED_AT, ORDERS.PAYMENT_DEADLINE_AT,
                        count, ORDER_RECIPIENTS.RECIPIENT_NAME, ORDER_RECIPIENTS.PHONE)
                .from(ORDERS).join(ORDER_RECIPIENTS).on(ORDER_RECIPIENTS.ORDER_ID.eq(ORDERS.ORDER_ID))
                .where(where).orderBy(ORDERS.CREATED_AT.desc(), ORDERS.ORDER_ID.desc()).limit(size + 1)
                .fetch(r -> new Summary(r.value1(), r.value2(), r.value3(), r.value4(), r.value5(), r.value6(),
                        r.value7(), r.value8(), r.value9(), MaskedRecipient.mask(r.value10(), r.value11())));
        if (found.size() <= size) {
            return new Page(found, null, false);
        }
        var last = found.get(size - 1);
        var next = BuyerOrderCursor.encode(new CursorPosition(last.createdAt(), last.orderId()), scope, filter);
        return new Page(found.subList(0, size), next, true);
    }

    record History(String fromStatus, String toStatus, String trigger, String actorType,
                   String actorId, String reason, Instant occurredAt) {
    }

    record Cancellation(String actorType, String actorId, String reason, Instant occurredAt) {
    }

    record Detail(String orderId, String orderNo, String checkoutId, String buyerId, String status,
                  String currency, long subtotalMinor, long shippingFeeMinor, long discountAmountMinor,
                  long totalAmountMinor, Instant createdAt, Instant paymentDeadlineAt, Instant paidAt,
                  Instant shippedAt, Instant deliveredAt, Instant completedAt, List<OrderItemView> items,
                  RecipientView recipient, ShipmentView shipment, List<History> history, Cancellation cancellation) {
    }

    Detail detail(String orderId) {
        repository.limitQueryWait();
        var order = dsl.selectFrom(ORDERS).where(ORDERS.ORDER_ID.eq(orderId))
                .fetchOptional().orElseThrow(BuyerOrderProblem::notFound);
        var items = repository.findOrderItems(orderId).stream().map(views::toItemView).toList();
        var recipient = repository.findOrderRecipient(orderId).orElseThrow();
        var shipment = order.getCarrier() == null ? null : new ShipmentView(order.getCarrier(), order.getTrackingNumber());
        var h = ORDER_STATUS_HISTORY;
        var history = dsl.select(h.FROM_STATUS, h.TO_STATUS, h.TRIGGER_CODE, h.ACTOR_TYPE,
                        h.ACTOR_ID, h.REASON, h.OCCURRED_AT)
                .from(h).where(h.ORDER_ID.eq(orderId)).orderBy(h.ORDER_VERSION)
                .fetch(org.jooq.Records.mapping(History::new));
        var cancellation = history.stream()
                .filter(e -> e.trigger().equals("STAFF_CANCEL") || e.trigger().equals("BUYER_CANCEL"))
                .map(e -> new Cancellation(e.actorType(), e.actorId(), e.reason(), e.occurredAt()))
                .findFirst().orElse(null);
        return new Detail(orderId, order.getOrderNo(), order.getCheckoutId(), order.getBuyerId(), order.getStatus(),
                order.getCurrency(), order.getSubtotalMinor(), order.getShippingFeeMinor(), order.getDiscountAmountMinor(),
                order.getTotalAmountMinor(), order.getCreatedAt(), order.getPaymentDeadlineAt(), order.getPaidAt(),
                order.getShippedAt(), order.getDeliveredAt(), order.getCompletedAt(), items,
                new RecipientView(recipient.name(), recipient.phone(), recipient.address()), shipment, history, cancellation);
    }
}

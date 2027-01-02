package io.github.joe830507.mercato.ordering.internal;

import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.github.joe830507.mercato.ordering.internal.CheckoutStore.Session;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.springframework.jdbc.core.SqlTypeValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
class CheckoutOrderWriter {
    private static final String ALPHABET = "23456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("uuuuMMdd")
            .withZone(ZoneId.of("Asia/Taipei"));
    private final SecureRandom random = new SecureRandom();
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final OrderStateMachine machine;
    private final OutboxWriter outbox;
    private final UuidV7Generator ids;

    CheckoutOrderWriter(JdbcClient jdbc, ObjectMapper json, OrderStateMachine machine, OutboxWriter outbox, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.machine = machine;
        this.outbox = outbox;
        ids = new UuidV7Generator(clock);
    }

    record Receipt(String checkoutId, String orderId, String orderNo, String currency, long subtotalMinor,
                   long shippingFeeMinor, long discountAmountMinor, long totalAmountMinor,
                   Instant createdAt, Instant paymentDeadlineAt) {}

    record EventItem(String skuId, int quantity, long unitPriceMinor) {}
    record Created(String orderId, String orderNo, String customerId, String currency,
                   long totalAmountMinor, List<EventItem> items, Instant expiresAt) {}

    String number(Instant created) {
        StringBuilder code = new StringBuilder("ORD-").append(DATE.format(created)).append('-');
        for (int i = 0; i < 6; i++) {
            code.append(ALPHABET.charAt(random.nextInt(ALPHABET.length())));
        }
        return code.toString();
    }

    // JdbcTemplate trace logging prints parameter.toString(). Bind through a value whose display is opaque.
    private static SqlTypeValue privateText(String value) {
        return (statement, index, type, name) -> statement.setString(index, value);
    }

    Receipt insert(Session session, CheckoutInput input, String correlation) {
        String id = "ord_" + ids.generate();
        var created = session.created().atOffset(ZoneOffset.UTC);
        for (int attempt = 0; attempt < 5; attempt++) {
            String number = number(session.created());
            int inserted = jdbc.sql("""
                    INSERT INTO mercato_ordering.orders
                        (order_id,order_no,checkout_id,buyer_id,seller_id,status,version,currency,subtotal_minor,
                         shipping_fee_minor,discount_amount_minor,total_amount_minor,payment_deadline_at,created_at,updated_at)
                    VALUES (?,?,?,?,?,?,1,?,?,0,0,?,?,?,?) ON CONFLICT (order_no) DO NOTHING
                    """).params(id, number, session.id(), input.buyer(), session.seller(), OrderStatus.PENDING_PAYMENT.name(),
                            session.currency(), session.total(), session.total(), session.deadline().atOffset(ZoneOffset.UTC),
                            created, created).update();
            if (inserted == 0) {
                continue;
            }
            int index = 0;
            for (var line : session.lines()) {
                jdbc.sql("""
                        INSERT INTO mercato_ordering.order_items
                            (order_id,sku_id,line_no,product_id,product_title,spec_name,attributes,
                             unit_price_minor,quantity,subtotal_minor)
                        VALUES (?,?,?,?,?,?,?::jsonb,?,?,?)
                        """).params(id, line.skuId(), ++index, line.productId(), line.productTitle(), line.specName(),
                                json.writeValueAsString(line.attributes()), line.unitPriceMinor(), line.quantity(),
                                line.subtotal()).update();
            }
            var recipient = input.recipient();
            jdbc.sql("""
                    INSERT INTO mercato_ordering.order_recipients (order_id,recipient_name,phone,address,created_at)
                    VALUES (?,?,?,?,?)
                    """).params(id, privateText(recipient.name()), privateText(recipient.phone()),
                            privateText(recipient.address()), created).update();
            machine.recordCreationHistory(id, input.buyer(), correlation, session.created());
            return new Receipt(session.id(), id, number, session.currency(), session.total(), 0, 0,
                    session.total(), session.created(), session.deadline());
        }
        throw new IllegalStateException("Order number collision limit reached");
    }

    void publish(Session session, Receipt order, String buyer, String correlation) {
        var items = session.lines().stream()
                .map(line -> new EventItem(line.skuId(), line.quantity(), line.unitPriceMinor())).toList();
        var data = new Created(order.orderId(), order.orderNo(), buyer, session.currency(),
                session.total(), items, session.deadline());
        outbox.write(EventTopics.ORDER_EVENTS_V1, EventEnvelope.<Created>builder()
                .eventId(ids.generate()).eventType("mercato.order.created").schemaVersion(1)
                .source(OrderStateMachine.EVENT_SOURCE).occurredAt(session.created())
                .aggregateType("order").aggregateId(order.orderId()).aggregateVersion(1)
                .partitionKey(session.id()).checkoutId(session.id()).sellerId(session.seller())
                .idempotencyKey(order.orderId() + ":v1:created").correlationId(correlation)
                .data(data).build());
    }
}

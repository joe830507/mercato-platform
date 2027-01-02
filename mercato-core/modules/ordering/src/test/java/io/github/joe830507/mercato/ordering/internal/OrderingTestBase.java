package io.github.joe830507.mercato.ordering.internal;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariDataSource;
import io.github.joe830507.mercato.libs.outbox.OutboxProperties;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.github.joe830507.mercato.libs.testsupport.MercatoContainers;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.jooq.DSLContext;
import org.jooq.SQLDialect;
import org.jooq.impl.DSL;
import org.junit.jupiter.api.AfterEach;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

/**
 * Runs ordering services against real PostgreSQL 18.7 with both {@code mercato_ordering} and
 * {@code mercato_outbox} migrations applied, and verifies ordering invariants I6, I9, I10 after every test.
 */
abstract class OrderingTestBase {

    static final Instant BASE_TIME = Instant.parse("2027-01-02T03:04:05.123456Z");
    static final String SELLER = "sel_self_operated";
    static final String STAFF = "acc_staff_01";
    static final String VALID_HASH = "a".repeat(64);
    private static final String ORDER_NO_ALPHABET = "23456789ABCDEFGHJKMNPQRSTVWXYZ";
    private static final AtomicInteger ORDER_NO_SEQ = new AtomicInteger(1);

    private static final PostgreSQLContainer POSTGRES = MercatoContainers.newPostgresContainer();
    static final HikariDataSource DATA_SOURCE = new HikariDataSource();

    static {
        POSTGRES.start();
        DATA_SOURCE.setJdbcUrl(POSTGRES.getJdbcUrl());
        DATA_SOURCE.setUsername(POSTGRES.getUsername());
        DATA_SOURCE.setPassword(POSTGRES.getPassword());
        DATA_SOURCE.setMaximumPoolSize(32);

        Flyway.configure()
                .dataSource(DATA_SOURCE)
                .schemas("mercato_outbox")
                .locations("classpath:db/migration/outbox")
                .load()
                .migrate();
        Flyway.configure()
                .dataSource(DATA_SOURCE)
                .schemas("mercato_ordering")
                .locations("classpath:db/migration/ordering")
                .load()
                .migrate();
    }

    static final JdbcTransactionManager TRANSACTIONS = new JdbcTransactionManager(DATA_SOURCE);
    static final TransactionTemplate TX = new TransactionTemplate(TRANSACTIONS);
    static final TransactionAwareDataSourceProxy TX_DATA_SOURCE = new TransactionAwareDataSourceProxy(DATA_SOURCE);
    static final JdbcClient JDBC = JdbcClient.create(TX_DATA_SOURCE);
    static final NamedParameterJdbcTemplate NAMED_JDBC = new NamedParameterJdbcTemplate(TX_DATA_SOURCE);
    static final DSLContext DSL_CONTEXT = DSL.using(TX_DATA_SOURCE, SQLDialect.POSTGRES);
    static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    final MutableClock clock = new MutableClock(BASE_TIME);
    final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    final OrderingMetrics orderingMetrics = new OrderingMetrics(meterRegistry);
    final OrderRepository repository = new OrderRepository(DSL_CONTEXT);
    final OutboxWriter outboxWriter = new OutboxWriter(NAMED_JDBC, OBJECT_MAPPER, clock, new OutboxProperties());
    final OrderStateMachine stateMachine = new OrderStateMachine(
            repository, outboxWriter, orderingMetrics, clock, TRANSACTIONS);
    final OrderingQueryService queryService = new OrderingQueryService(repository, clock, TRANSACTIONS);

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;

        MutableClock(Instant initial) {
            this.current = new AtomicReference<>(initial);
        }

        void set(Instant instant) {
            current.set(instant);
        }

        void advanceMillis(long millis) {
            current.updateAndGet(t -> t.plusMillis(millis));
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }

    record SeededOrder(String requestId, String checkoutId, String orderId, String orderNo, String buyerId, Instant deadline) {
    }

    static String newId(String prefix) {
        return prefix + "_" + UUID.randomUUID().toString().replace("-", "");
    }

    static String nextOrderNo() {
        int seq = ORDER_NO_SEQ.getAndIncrement();
        char[] code = new char[6];
        int rem = seq;
        for (int i = 5; i >= 0; i--) {
            code[i] = ORDER_NO_ALPHABET.charAt(rem % ORDER_NO_ALPHABET.length());
            rem /= ORDER_NO_ALPHABET.length();
        }
        return "ORD-20270102-" + new String(code);
    }

    /** Seeds a fresh PENDING_PAYMENT order (version 1) with creation history (CHECKOUT / BUYER). */
    SeededOrder seedPendingOrder(Instant createdAt, Instant deadline) {
        String requestId = newId("crq");
        String checkoutId = newId("chk");
        String orderId = newId("ord");
        String orderNo = nextOrderNo();
        String buyerId = newId("acc_buyer");
        String correlationId = "corr-" + orderId;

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
                            128000, 0, 0, 128000, :deadline, :now, :now)
                    """)
                    .param("checkoutId", checkoutId)
                    .param("requestId", requestId)
                    .param("deadline", deadline.atOffset(ZoneOffset.UTC))
                    .param("now", createdAt.atOffset(ZoneOffset.UTC))
                    .update();

            JDBC.sql("""
                    INSERT INTO mercato_ordering.orders
                        (order_id, order_no, checkout_id, buyer_id, seller_id, status, version,
                         currency, subtotal_minor, shipping_fee_minor, discount_amount_minor, total_amount_minor,
                         payment_deadline_at, created_at, updated_at)
                    VALUES (:orderId, :orderNo, :checkoutId, :buyerId, :sellerId, 'PENDING_PAYMENT', 1,
                            'TWD', 128000, 0, 0, 128000, :deadline, :now, :now)
                    """)
                    .param("orderId", orderId)
                    .param("orderNo", orderNo)
                    .param("checkoutId", checkoutId)
                    .param("buyerId", buyerId)
                    .param("sellerId", SELLER)
                    .param("deadline", deadline.atOffset(ZoneOffset.UTC))
                    .param("now", createdAt.atOffset(ZoneOffset.UTC))
                    .update();

            stateMachine.recordCreationHistory(orderId, buyerId, correlationId, createdAt);
        });

        return new SeededOrder(requestId, checkoutId, orderId, orderNo, buyerId, deadline);
    }

    SeededOrder seedPendingOrder() {
        Instant now = clock.instant();
        return seedPendingOrder(now, now.plusSeconds(900));
    }

    void setSettledPaymentId(String checkoutId, String paymentId) {
        TX.executeWithoutResult(tx -> JDBC.sql("""
                UPDATE mercato_ordering.checkout_sessions
                   SET settled_payment_id = :paymentId,
                       updated_at = :now
                 WHERE checkout_id = :checkoutId
                """)
                .param("paymentId", paymentId)
                .param("checkoutId", checkoutId)
                .param("now", clock.instant().atOffset(ZoneOffset.UTC))
                .update());
    }

    /** Drives a fresh order through valid transitions to reach {@code targetStatus}. */
    SeededOrder seedOrderInStatus(OrderStatus targetStatus) {
        SeededOrder order = seedPendingOrder();
        String corr = "corr-seed-" + order.orderId();
        switch (targetStatus) {
            case PENDING_PAYMENT -> { }
            case EXPIRED -> {
                clock.set(order.deadline());
                assertThat(stateMachine.transition(OrderTransitionRequest.paymentTimeout(order.orderId(), corr))
                        .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
            }
            case CANCELLED -> assertThat(stateMachine.transition(
                    OrderTransitionRequest.buyerCancel(order.orderId(), order.buyerId(), "changed my mind", corr))
                    .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
            case PAID, PREPARING, SHIPPED, DELIVERED, COMPLETED, CANCELLING -> {
                String paymentId = newId("pay");
                setSettledPaymentId(order.checkoutId(), paymentId);
                assertThat(stateMachine.transition(
                        OrderTransitionRequest.paymentConfirmed(order.orderId(), clock.instant(), corr, null))
                        .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
                if (targetStatus == OrderStatus.PAID) {
                    return order;
                }
                if (targetStatus == OrderStatus.CANCELLING) {
                    assertThat(stateMachine.transition(
                            OrderTransitionRequest.buyerCancel(order.orderId(), order.buyerId(), "cancel after pay", corr))
                            .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
                    return order;
                }
                assertThat(stateMachine.transition(
                        OrderTransitionRequest.accept(order.orderId(), STAFF, corr))
                        .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
                if (targetStatus == OrderStatus.PREPARING) {
                    return order;
                }
                assertThat(stateMachine.transition(
                        OrderTransitionRequest.ship(order.orderId(), STAFF, "TCAT", "TRK-123456", corr))
                        .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
                if (targetStatus == OrderStatus.SHIPPED) {
                    return order;
                }
                assertThat(stateMachine.transition(
                        OrderTransitionRequest.deliver(order.orderId(), STAFF, corr))
                        .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
                if (targetStatus == OrderStatus.DELIVERED) {
                    return order;
                }
                assertThat(stateMachine.transition(
                        OrderTransitionRequest.confirmReceipt(order.orderId(), order.buyerId(), corr))
                        .outcome()).isEqualTo(OrderTransitionResult.Outcome.TRANSITIONED);
            }
        }
        return order;
    }

    record OutboxRow(String topic, String eventType, String idempotencyKey, String partitionKey, String payload) {
    }

    List<OutboxRow> outboxEventsForCheckout(String checkoutId) {
        return JDBC.sql("""
                SELECT topic, event_type, idempotency_key, partition_key, payload::text
                  FROM mercato_outbox.outbox_events
                 WHERE partition_key = :checkoutId
                 ORDER BY sequence_id ASC
                """)
                .param("checkoutId", checkoutId)
                .query((rs, rowNum) -> new OutboxRow(
                        rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)))
                .list();
    }

    int rejectionCount(String orderId) {
        return JDBC.sql("SELECT COUNT(*) FROM mercato_ordering.order_transition_rejections WHERE order_id = :id")
                .param("id", orderId)
                .query(Integer.class)
                .single();
    }

    @AfterEach
    void invariantsHold() {
        // I6 & I10: gapless history starting at version 1, chained from_status -> to_status, matching orders.status
        List<String> brokenOrders = JDBC.sql("""
                WITH hist AS (
                    SELECT order_id,
                           order_version,
                           from_status,
                           to_status,
                           trigger_code,
                           actor_type,
                           ROW_NUMBER() OVER (PARTITION BY order_id ORDER BY order_version) AS rn,
                           LAG(to_status) OVER (PARTITION BY order_id ORDER BY order_version) AS prev_to,
                           MAX(order_version) OVER (PARTITION BY order_id) AS max_ver
                      FROM mercato_ordering.order_status_history
                )
                SELECT o.order_id
                  FROM mercato_ordering.orders o
                  LEFT JOIN hist h ON h.order_id = o.order_id
                 WHERE h.order_id IS NULL
                    OR h.order_version <> h.rn
                    OR (h.order_version = 1 AND (h.from_status IS NOT NULL OR h.trigger_code <> 'CHECKOUT' OR h.actor_type <> 'BUYER'))
                    OR (h.order_version > 1 AND h.from_status <> h.prev_to)
                    OR (h.order_version = h.max_ver AND (h.to_status <> o.status OR h.order_version <> o.version))
                """)
                .query(String.class)
                .list();
        assertThat(brokenOrders)
                .as("Orders violating I6/I10 (gapless chained status history matching orders.status/version)")
                .isEmpty();

        // I9: amount balance and TWD whole dollars
        List<String> badAmounts = JDBC.sql("""
                SELECT order_id
                  FROM mercato_ordering.orders
                 WHERE total_amount_minor <> subtotal_minor + shipping_fee_minor - discount_amount_minor
                    OR (currency = 'TWD' AND total_amount_minor % 100 <> 0)
                """)
                .query(String.class)
                .list();
        assertThat(badAmounts).as("Orders violating I9 (amount balance / TWD whole dollar)").isEmpty();
    }
}

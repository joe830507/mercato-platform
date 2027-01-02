package io.github.joe830507.mercato.ordering.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

/**
 * Verifies V2 migration constraints, append-only triggers, and zero SQL NOW() / CURRENT_TIMESTAMP
 * (ORD-QA-16, docs/design/ordering.md Section 2).
 */
class OrderingMigrationConstraintTest extends OrderingTestBase {

    private static final OffsetDateTime T0 = BASE_TIME.atOffset(ZoneOffset.UTC);
    private static final OffsetDateTime T1 = BASE_TIME.plusSeconds(900).atOffset(ZoneOffset.UTC);

    @Test
    void uniqueConstraintsRejectDuplicatesWith23505() {
        SeededOrder existing = seedPendingOrder();

        // 1. uq_checkout_requests_key: duplicate (buyer_id, idempotency_key)
        String key = newId("idem_dup");
        String buyer = newId("acc_dup");
        insertProcessingRequest(newId("crq"), buyer, key);
        assertSqlState("23505", () -> insertProcessingRequest(newId("crq"), buyer, key));

        // 2. uq_checkout_sessions_live: second OPEN/ORDERED session for same request_id
        String reqId = newId("crq");
        insertProcessingRequest(reqId, newId("acc"), newId("idem"));
        insertSession(newId("chk"), reqId, "OPEN");
        assertSqlState("23505", () -> insertSession(newId("chk"), reqId, "OPEN"));

        // 3. uq_orders_order_no: duplicate order_no
        String otherReq = newId("crq");
        String otherChk = newId("chk");
        insertProcessingRequest(otherReq, newId("acc"), newId("idem"));
        insertSession(otherChk, otherReq, "ORDERED");
        assertSqlState("23505", () -> JDBC.sql("""
                INSERT INTO mercato_ordering.orders
                    (order_id, order_no, checkout_id, buyer_id, seller_id, status, version,
                     currency, subtotal_minor, shipping_fee_minor, discount_amount_minor, total_amount_minor,
                     payment_deadline_at, created_at, updated_at)
                VALUES (:id, :orderNo, :chk, :buyer, :seller, 'PENDING_PAYMENT', 1,
                        'TWD', 10000, 0, 0, 10000, :t1, :t0, :t0)
                """)
                .param("id", newId("ord"))
                .param("orderNo", existing.orderNo())
                .param("chk", otherChk)
                .param("buyer", newId("acc"))
                .param("seller", SELLER)
                .param("t0", T0)
                .param("t1", T1)
                .update());

        // 4. uq_orders_checkout_seller: second order for same (checkout_id, seller_id)
        assertSqlState("23505", () -> JDBC.sql("""
                INSERT INTO mercato_ordering.orders
                    (order_id, order_no, checkout_id, buyer_id, seller_id, status, version,
                     currency, subtotal_minor, shipping_fee_minor, discount_amount_minor, total_amount_minor,
                     payment_deadline_at, created_at, updated_at)
                VALUES (:id, :orderNo, :chk, :buyer, :seller, 'PENDING_PAYMENT', 1,
                        'TWD', 10000, 0, 0, 10000, :t1, :t0, :t0)
                """)
                .param("id", newId("ord"))
                .param("orderNo", nextOrderNo())
                .param("chk", existing.checkoutId())
                .param("buyer", existing.buyerId())
                .param("seller", SELLER)
                .param("t0", T0)
                .param("t1", T1)
                .update());

        // 5. uq_payment_decisions_settled: second SETTLED decision for same checkout_id
        insertPaymentDecision(newId("pay"), existing.checkoutId(), existing.orderId(), "SETTLED", null);
        assertSqlState("23505", () ->
                insertPaymentDecision(newId("pay"), existing.checkoutId(), existing.orderId(), "SETTLED", null));
    }

    @Test
    void checkConstraintsRejectInvalidDataWith23514IncludingNullTraps() {
        // 1. chk_checkout_requests_result NULL trap: COMPLETED with result_status IS NULL
        assertSqlState("23514", () -> JDBC.sql("""
                INSERT INTO mercato_ordering.checkout_requests
                    (request_id, buyer_id, idempotency_key, content_hash, status,
                     result_status, result_code, result_body, created_at, updated_at)
                VALUES (:id, :buyer, :key, :hash, 'COMPLETED', NULL, NULL, CAST('{}' AS jsonb), :t0, :t0)
                """)
                .param("id", newId("crq"))
                .param("buyer", newId("acc"))
                .param("key", newId("idem"))
                .param("hash", VALID_HASH)
                .param("t0", T0)
                .update());

        // 2. chk_checkout_requests_result NULL trap: COMPLETED 409 with result_code IS NULL
        assertSqlState("23514", () -> JDBC.sql("""
                INSERT INTO mercato_ordering.checkout_requests
                    (request_id, buyer_id, idempotency_key, content_hash, status,
                     result_status, result_code, result_body, created_at, updated_at)
                VALUES (:id, :buyer, :key, :hash, 'COMPLETED', 409, NULL, CAST('{}' AS jsonb), :t0, :t0)
                """)
                .param("id", newId("crq"))
                .param("buyer", newId("acc"))
                .param("key", newId("idem"))
                .param("hash", VALID_HASH)
                .param("t0", T0)
                .update());

        // 3. chk_orders_order_no rejects ambiguous characters O, I, L, U
        String reqId = newId("crq");
        String chkId = newId("chk");
        insertProcessingRequest(reqId, newId("acc"), newId("idem"));
        insertSession(chkId, reqId, "ORDERED");
        for (String badNo : List.of("ORD-20270102-O23456", "ORD-20270102-I23456",
                "ORD-20270102-L23456", "ORD-20270102-U23456")) {
            assertSqlState("23514", () -> insertRawOrder(newId("ord"), badNo, chkId, "TWD", 10000, 10000));
        }

        // 4. chk_orders_twd_whole_dollar rejects non-100 multiple
        assertSqlState("23514", () -> insertRawOrder(newId("ord"), nextOrderNo(), chkId, "TWD", 10050, 10050));

        // 5. chk_orders_amounts rejects unbalanced total
        assertSqlState("23514", () -> insertRawOrder(newId("ord"), nextOrderNo(), chkId, "TWD", 10000, 12000));

        // 6. chk_order_recipients_phone rejects non-Taiwan mobile
        SeededOrder order = seedPendingOrder();
        assertSqlState("23514", () -> JDBC.sql("""
                INSERT INTO mercato_ordering.order_recipients
                    (order_id, recipient_name, phone, address, created_at)
                VALUES (:id, '王小明', '0212345678', '台北市信義區測試路1號', :t0)
                """)
                .param("id", order.orderId())
                .param("t0", T0)
                .update());

        // 7. chk_order_status_history_actor: SYSTEM with non-null actor_id
        assertSqlState("23514", () -> JDBC.sql("""
                INSERT INTO mercato_ordering.order_status_history
                    (order_id, order_version, from_status, to_status, trigger_code,
                     actor_type, actor_id, correlation_id, occurred_at)
                VALUES (:id, 2, 'PENDING_PAYMENT', 'EXPIRED', 'PAYMENT_TIMEOUT',
                        'SYSTEM', 'should_be_null', 'corr-1', :t0)
                """)
                .param("id", order.orderId())
                .param("t0", T0)
                .update());

        // 8. chk_order_transition_rejections_actor: SYSTEM rejected
        assertSqlState("23514", () -> JDBC.sql("""
                INSERT INTO mercato_ordering.order_transition_rejections
                    (order_id, current_status, trigger_code, actor_type, actor_id, correlation_id, occurred_at)
                VALUES (:id, 'PENDING_PAYMENT', 'PAYMENT_TIMEOUT', 'SYSTEM', 'sys', 'corr-1', :t0)
                """)
                .param("id", order.orderId())
                .param("t0", T0)
                .update());

        // 9. chk_payment_decisions_outcome: REFUND with null refund_reason
        assertSqlState("23514", () ->
                insertPaymentDecision(newId("pay"), order.checkoutId(), order.orderId(), "REFUND", null));
    }

    @Test
    void appendOnlyTriggersBlockMutationAndRecipientsAllowDelete() {
        SeededOrder order = seedPendingOrder();

        // Insert item, recipient, payment_decision
        JDBC.sql("""
                INSERT INTO mercato_ordering.order_items
                    (order_id, sku_id, line_no, product_id, product_title, spec_name,
                     attributes, unit_price_minor, quantity, subtotal_minor)
                VALUES (:id, 'sku_1', 1, 'prd_1', 'Coffee', '250g', CAST('{}' AS jsonb), 64000, 2, 128000)
                """)
                .param("id", order.orderId())
                .update();

        JDBC.sql("""
                INSERT INTO mercato_ordering.order_recipients
                    (order_id, recipient_name, phone, address, created_at)
                VALUES (:id, '王小明', '0912345678', '台北市信義區測試路1號', :t0)
                """)
                .param("id", order.orderId())
                .param("t0", T0)
                .update();

        String paymentId = newId("pay");
        insertPaymentDecision(paymentId, order.checkoutId(), order.orderId(), "SETTLED", null);

        // order_items: UPDATE, DELETE, and TRUNCATE blocked
        assertThatThrownBy(() -> JDBC.sql("UPDATE mercato_ordering.order_items SET quantity = 3 WHERE order_id = :id")
                .param("id", order.orderId()).update())
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> JDBC.sql("DELETE FROM mercato_ordering.order_items WHERE order_id = :id")
                .param("id", order.orderId()).update())
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> JDBC.sql("TRUNCATE mercato_ordering.order_items").update())
                .hasMessageContaining("append-only");

        // order_status_history: UPDATE, DELETE, and TRUNCATE blocked
        assertThatThrownBy(() -> JDBC.sql("UPDATE mercato_ordering.order_status_history SET reason = 'x' WHERE order_id = :id")
                .param("id", order.orderId()).update())
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> JDBC.sql("DELETE FROM mercato_ordering.order_status_history WHERE order_id = :id")
                .param("id", order.orderId()).update())
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> JDBC.sql("TRUNCATE mercato_ordering.order_status_history").update())
                .hasMessageContaining("append-only");

        // payment_decisions: UPDATE, DELETE, and TRUNCATE blocked
        assertThatThrownBy(() -> JDBC.sql("UPDATE mercato_ordering.payment_decisions SET decision = 'REFUND' WHERE payment_id = :id")
                .param("id", paymentId).update())
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> JDBC.sql("DELETE FROM mercato_ordering.payment_decisions WHERE payment_id = :id")
                .param("id", paymentId).update())
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> JDBC.sql("TRUNCATE mercato_ordering.payment_decisions").update())
                .hasMessageContaining("append-only");

        // order_recipients: DELETE allowed (for future legal PII erasure)
        int deleted = JDBC.sql("DELETE FROM mercato_ordering.order_recipients WHERE order_id = :id")
                .param("id", order.orderId())
                .update();
        assertThat(deleted).isEqualTo(1);
    }

    @Test
    void migrationAndOrderingBusinessCodeContainZeroNowOrCurrentTimestamp() throws IOException {
        Path migration = Path.of("src/main/resources/db/migration/ordering/V2__create_checkout_and_order_tables.sql");
        String sql = Files.readString(migration);
        Pattern forbiddenSql = Pattern.compile("(?i)\\b(NOW\\s*\\(|CURRENT_TIMESTAMP|DEFAULT\\s+.*TIMESTAMP)");
        assertThat(forbiddenSql.matcher(sql).find())
                .as("V2 migration must not use NOW(), CURRENT_TIMESTAMP, or timestamp DEFAULT")
                .isFalse();

        // Also check all non-generated Java sources in ordering main (stripping comments)
        Path javaRoot = Path.of("src/main/java/io/github/joe830507/mercato/ordering");
        Pattern blockComment = Pattern.compile("/\\*.*?\\*/", Pattern.DOTALL);
        Pattern lineComment = Pattern.compile("//.*");
        Pattern forbiddenCode = Pattern.compile("(?i)\\b(NOW\\s*\\(|CURRENT_TIMESTAMP|Instant\\.now\\s*\\(|OffsetDateTime\\.now\\s*\\()");
        try (var paths = Files.walk(javaRoot)) {
            List<Path> offending = paths
                    .filter(Files::isRegularFile)
                    .filter(p -> !p.toString().replace('\\', '/').contains("/internal/jooq/"))
                    .filter(p -> {
                        try {
                            String stripped = blockComment.matcher(Files.readString(p)).replaceAll("");
                            stripped = lineComment.matcher(stripped).replaceAll("");
                            return forbiddenCode.matcher(stripped).find();
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    })
                    .toList();
            assertThat(offending)
                    .as("Ordering business code must use injected Clock, never NOW()/CURRENT_TIMESTAMP/Instant.now()")
                    .isEmpty();
        }
    }

    private void insertProcessingRequest(String requestId, String buyerId, String key) {
        JDBC.sql("""
                INSERT INTO mercato_ordering.checkout_requests
                    (request_id, buyer_id, idempotency_key, content_hash, status, created_at, updated_at)
                VALUES (:id, :buyer, :key, :hash, 'PROCESSING', :t0, :t0)
                """)
                .param("id", requestId)
                .param("buyer", buyerId)
                .param("key", key)
                .param("hash", VALID_HASH)
                .param("t0", T0)
                .update();
    }

    private void insertSession(String checkoutId, String requestId, String status) {
        JDBC.sql("""
                INSERT INTO mercato_ordering.checkout_sessions
                    (checkout_id, request_id, status, items, currency,
                     subtotal_minor, shipping_fee_minor, discount_amount_minor, total_amount_minor,
                     payment_deadline_at, created_at, updated_at)
                VALUES (:chk, :req, :status, CAST('[{"skuId":"sku_1"}]' AS jsonb), 'TWD',
                        10000, 0, 0, 10000, :t1, :t0, :t0)
                """)
                .param("chk", checkoutId)
                .param("req", requestId)
                .param("status", status)
                .param("t0", T0)
                .param("t1", T1)
                .update();
    }

    private void insertRawOrder(String orderId, String orderNo, String checkoutId, String currency, long sub, long total) {
        JDBC.sql("""
                INSERT INTO mercato_ordering.orders
                    (order_id, order_no, checkout_id, buyer_id, seller_id, status, version,
                     currency, subtotal_minor, shipping_fee_minor, discount_amount_minor, total_amount_minor,
                     payment_deadline_at, created_at, updated_at)
                VALUES (:id, :orderNo, :chk, :buyer, :seller, 'PENDING_PAYMENT', 1,
                        :currency, :sub, 0, 0, :total, :t1, :t0, :t0)
                """)
                .param("id", orderId)
                .param("orderNo", orderNo)
                .param("chk", checkoutId)
                .param("buyer", newId("acc"))
                .param("seller", SELLER)
                .param("currency", currency)
                .param("sub", sub)
                .param("total", total)
                .param("t0", T0)
                .param("t1", T1)
                .update();
    }

    private void insertPaymentDecision(String paymentId, String checkoutId, String orderId, String decision, String reason) {
        JDBC.sql("""
                INSERT INTO mercato_ordering.payment_decisions
                    (payment_id, checkout_id, order_id, decision, refund_reason,
                     amount_minor, currency, first_confirmed_at, event_id, decided_at)
                VALUES (:pay, :chk, :ord, :dec, :reason, 128000, 'TWD', :t0, :eventId, :t0)
                """)
                .param("pay", paymentId)
                .param("chk", checkoutId)
                .param("ord", orderId)
                .param("dec", decision)
                .param("reason", reason)
                .param("t0", T0)
                .param("eventId", UUID.randomUUID())
                .update();
    }

    private static void assertSqlState(String expectedState, Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(DataAccessException.class)
                .satisfies(ex -> {
                    SQLException sql = findSqlException(ex);
                    assertThat((Object) sql).isNotNull();
                    assertThat(sql.getSQLState()).isEqualTo(expectedState);
                });
    }

    private static SQLException findSqlException(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sql) {
                return sql;
            }
        }
        return null;
    }
}

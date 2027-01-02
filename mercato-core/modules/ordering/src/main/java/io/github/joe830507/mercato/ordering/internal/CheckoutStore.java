package io.github.joe830507.mercato.ordering.internal;

import io.github.joe830507.mercato.catalog.api.SkuAttribute;
import io.github.joe830507.mercato.catalog.api.SkuOffer;
import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.inventory.api.ReservationLine;
import io.github.joe830507.mercato.inventory.api.ReservationStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.jdbc.core.SqlTypeValue;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

@Repository
class CheckoutStore {
    record Request(String id, String hash, UUID token, Instant until, String checkoutId, CheckoutResult result) {
        @Override public String toString() { return "CheckoutRequest[redacted]"; }

        boolean available(Instant now) {
            return result == null && (until == null || !now.isBefore(until));
        }
    }

    record Line(String skuId, int quantity, long unitPriceMinor, String sellerId, String productId,
                String productTitle, String specName, List<SkuAttribute> attributes, String currency) {
        static Line from(SkuOffer offer, int quantity) {
            var sku = offer.sku();
            return new Line(sku.skuId(), quantity, sku.priceMinor(), sku.sellerId(), offer.productId(),
                    offer.productTitle(), sku.specName(), sku.attributes(), sku.currency());
        }

        long subtotal() { return Math.multiplyExact(quantity, unitPriceMinor); }
        ReservationLine reservation() { return new ReservationLine(skuId, quantity); }
    }

    record Session(String id, List<Line> lines, Instant created, Instant deadline, long total) {
        String currency() { return lines.getFirst().currency(); }
        String seller() { return lines.getFirst().sellerId(); }
    }

    static class LostLease extends RuntimeException {}
    static class UnknownCommit extends RuntimeException {}
    record Compensation(CheckoutResult result, boolean released) {}

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final TransactionTemplate catalogTx;
    private final OrderingMetrics metrics;
    private final CheckoutPolicy policy;

    CheckoutStore(JdbcClient jdbc, ObjectMapper json, Clock clock, PlatformTransactionManager transactions,
                  OrderingMetrics metrics, CheckoutPolicy policy) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
        this.metrics = metrics;
        this.policy = policy;
        tx = template(transactions, 10);
        catalogTx = template(transactions, 5);
    }

    private static TransactionTemplate template(PlatformTransactionManager transactions, int timeoutSeconds) {
        TransactionTemplate template = new TransactionTemplate(transactions);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        template.setTimeout(timeoutSeconds);
        return template;
    }

    private <T> T transaction(Supplier<T> work) {
        return transaction(tx, 10, work);
    }

    private <T> T transaction(TransactionTemplate template, int timeoutSeconds, Supplier<T> work) {
        boolean[] completed = {false};
        try {
            return template.execute(status -> {
                jdbc.sql("""
                        SELECT set_config('lock_timeout','3s',true),
                               set_config('statement_timeout','5s',true),
                               set_config('transaction_timeout',?,true)
                        """).param(timeoutSeconds + "s").query((rs, row) -> rs.getString(1)).single();
                T result = work.get();
                completed[0] = true;
                return result;
            });
        } catch (RuntimeException failure) {
            metrics.countLockTimeout(OrderingMetrics.LockOperation.CHECKOUT, failure);
            if (completed[0]) {
                throw new UnknownCommit();
            }
            throw failure;
        }
    }

    <T> T catalog(Supplier<T> lookup) {
        return transaction(catalogTx, 5, lookup);
    }

    private OffsetDateTime clockMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
    }

    Request find(CheckoutInput input) {
        return transaction(() -> jdbc.sql("""
                SELECT * FROM mercato_ordering.checkout_requests WHERE buyer_id=? AND idempotency_key=?
                """).params(input.buyer(), input.key()).query(this::request).optional().orElse(null));
    }

    // An ambiguous bind or takeover can only be continued by the owner of the newly minted token.
    Request resolveClaim(CheckoutInput input, UUID token) {
        return transaction(() -> jdbc.sql("""
                SELECT * FROM mercato_ordering.checkout_requests
                 WHERE buyer_id=? AND idempotency_key=? FOR UPDATE
                """).params(input.buyer(), input.key()).query(this::request).optional()
                .filter(row -> token.equals(row.token()) || row.result() != null)
                .orElseThrow(UnknownCommit::new));
    }

    private Request request(ResultSet rs, int row) throws SQLException {
        var until = rs.getTimestamp("lease_until");
        String body = rs.getString("result_body");
        return new Request(rs.getString("request_id"), rs.getString("content_hash"),
                rs.getObject("lease_token", UUID.class), until == null ? null : until.toInstant(),
                rs.getString("checkout_id"), body == null ? null : new CheckoutResult(
                        rs.getInt("result_status"), rs.getString("result_code"),
                        rs.getInt("result_status") == 201 ? json.readValue(body, CheckoutOrderWriter.Receipt.class)
                                : json.readTree(body), true));
    }

    Request bind(CheckoutInput input, String hash, UUID token) {
        return transaction(() -> {
            var start = clockMicros();
            SqlTypeValue fingerprint = (statement, index, type, name) -> statement.setString(index, hash);
            return jdbc.sql("""
                    INSERT INTO mercato_ordering.checkout_requests
                        (request_id,buyer_id,idempotency_key,content_hash,status,lease_token,lease_until,created_at,updated_at)
                    VALUES (?,?,?,?,'PROCESSING',?,?,?,?)
                    ON CONFLICT (buyer_id,idempotency_key) DO NOTHING RETURNING *
                    """).params("crq_" + UUID.randomUUID(), input.buyer(), input.key(), fingerprint,
                            token, start.plus(policy.lease()), start, start)
                    .query(this::request).optional().orElse(null);
        });
    }

    private Request lock(String id) {
        return jdbc.sql("SELECT * FROM mercato_ordering.checkout_requests WHERE request_id=? FOR UPDATE")
                .param(id).query(this::request).single();
    }

    Request take(String id, UUID token, long remainingMillis) {
        return transaction(() -> {
            if (remainingMillis < 3000) {
                jdbc.sql("SELECT set_config('lock_timeout', ?, true)")
                        .param(Math.max(1, remainingMillis) + "ms").query(String.class).single();
            }
            Request current = lock(id);
            var start = clockMicros();
            if (!current.available(start.toInstant())) {
                return current;
            }
            return jdbc.sql("""
                    UPDATE mercato_ordering.checkout_requests SET lease_token=?,lease_until=?,updated_at=?
                    WHERE request_id=? RETURNING *
                    """).params(token, start.plus(policy.lease()), start, id).query(this::request).single();
        });
    }

    private Request owned(Request lease) {
        Request current = lock(lease.id());
        if (!lease.token().equals(current.token())) {
            throw new LostLease();
        }
        return current;
    }

    Session resume(Request lease) {
        return transaction(() -> lockOpen(owned(lease).checkoutId()));
    }

    private Session lockOpen(String id) {
        return jdbc.sql("""
                SELECT * FROM mercato_ordering.checkout_sessions
                 WHERE checkout_id=? AND status='OPEN' FOR UPDATE
                """).param(id).query((rs, n) -> new Session(id,
                        Arrays.asList(json.readValue(rs.getString("items"), Line[].class)),
                        rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("payment_deadline_at").toInstant(),
                        rs.getLong("total_amount_minor"))).single();
    }

    Session open(Request lease, List<Line> lines) {
        return transaction(() -> {
            owned(lease);
            var start = clockMicros();
            var end = start.plusMinutes(15);
            long total = lines.stream().mapToLong(Line::subtotal).reduce(0, Math::addExact);
            Session session = new Session("chk_" + UUID.randomUUID(), lines, start.toInstant(), end.toInstant(), total);
            jdbc.sql("""
                    INSERT INTO mercato_ordering.checkout_sessions
                        (checkout_id,request_id,status,items,currency,subtotal_minor,shipping_fee_minor,
                         discount_amount_minor,total_amount_minor,payment_deadline_at,created_at,updated_at)
                    VALUES (?,?,'OPEN',?::jsonb,?,?,0,0,?,?,?,?)
                    """).params(session.id(), lease.id(), json.writeValueAsString(lines), session.currency(),
                            total, total, end, start, start).update();
            jdbc.sql("UPDATE mercato_ordering.checkout_requests SET checkout_id=?,updated_at=? WHERE request_id=?")
                    .params(session.id(), start, lease.id()).update();
            return session;
        });
    }

    CheckoutResult reject(Request lease, CheckoutResult result) {
        return transaction(() -> {
            owned(lease);
            return complete(lease, null, result);
        });
    }

    private CheckoutResult complete(Request lease, String checkoutId, CheckoutResult result) {
        jdbc.sql("""
                UPDATE mercato_ordering.checkout_requests SET status='COMPLETED',lease_token=NULL,lease_until=NULL,
                       checkout_id=?,result_status=?,result_code=?,result_body=?::jsonb,updated_at=? WHERE request_id=?
                """).param(checkoutId).param(result.status()).param(result.code()).param(json.writeValueAsString(result.body()))
                .param(clockMicros()).param(lease.id()).update();
        return result;
    }

    CheckoutResult create(Request lease, Session reserved, CheckoutInput input, String correlation,
                          CheckoutOrderWriter writer) {
        return transaction(() -> {
            Session session = lockOpen(owned(lease).checkoutId());
            if (!session.id().equals(reserved.id())) {
                throw new CheckoutFailure("SESSION_REPLACED");
            }
            if (!clock.instant().isBefore(session.deadline())) {
                throw new CheckoutFailure("SESSION_EXPIRED");
            }
            var order = writer.insert(session, input, correlation);
            jdbc.sql("UPDATE mercato_ordering.checkout_sessions SET status='ORDERED',updated_at=? WHERE checkout_id=?")
                    .params(clockMicros(), session.id()).update();
            var result = complete(lease, session.id(), new CheckoutResult(201, null, order));
            writer.publish(session, order, input.buyer(), correlation);
            return result;
        });
    }

    // Locking the request first also resolves an ambiguous COMMIT. A committed order cleared the token
    // atomically with its 201, so a stale worker cannot touch its session or its reservation.
    Compensation compensate(Request lease, InventoryModuleApi inventory, CheckoutResult failure, boolean restart) {
        return transaction(() -> {
            Request current = lock(lease.id());
            if (current.result() != null) {
                return new Compensation(current.result(), false);
            }
            if (!lease.token().equals(current.token())) {
                throw new LostLease();
            }
            boolean released = false;
            if (current.checkoutId() != null) {
                Session session = lockOpen(current.checkoutId());
                jdbc.sql("UPDATE mercato_ordering.checkout_sessions SET status='VOIDED',updated_at=? WHERE checkout_id=?")
                        .params(clockMicros(), session.id()).update();
                var status = inventory.release(session.id()).status();
                if (status != ReservationStatus.RELEASED && status != ReservationStatus.CANCELLED_RESTOCKED) {
                    throw new CheckoutFailure("RESERVATION_NOT_RELEASED");
                }
                released = true;
            }
            if (failure != null && failure.status() == 409) {
                return new Compensation(complete(lease, null, failure), released);
            }
            if (restart) {
                jdbc.sql("""
                        UPDATE mercato_ordering.checkout_requests SET checkout_id=NULL,updated_at=? WHERE request_id=?
                        """).params(clockMicros(), lease.id()).update();
            } else {
                jdbc.sql("""
                        UPDATE mercato_ordering.checkout_requests
                           SET checkout_id=NULL,lease_token=NULL,lease_until=NULL,updated_at=? WHERE request_id=?
                        """).params(clockMicros(), lease.id()).update();
            }
            return new Compensation(failure, released);
        });
    }
}

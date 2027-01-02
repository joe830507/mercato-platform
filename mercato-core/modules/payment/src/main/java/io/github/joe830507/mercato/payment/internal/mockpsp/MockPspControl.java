package io.github.joe830507.mercato.payment.internal.mockpsp;

import io.github.joe830507.mercato.payment.internal.gateway.PaymentFailureCode;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * In-process test control handle for Mock PSP (docs/design/payment.md §10.4).
 * Never exposed via HTTP.
 */
public final class MockPspControl {

    private static final int DEFAULT_SETTLEMENT_PAGE_SIZE = 100;

    private final JdbcClient jdbcClient;
    private final TransactionTemplate requiresNew;
    private final Clock clock;

    private final AtomicBoolean webhooksPaused = new AtomicBoolean(false);
    private final AtomicInteger settlementPageSize = new AtomicInteger(DEFAULT_SETTLEMENT_PAGE_SIZE);
    private final Map<String, Integer> refundFailureCounts = new ConcurrentHashMap<>();

    MockPspControl(JdbcClient jdbcClient, PlatformTransactionManager transactionManager, Clock clock) {
        this.jdbcClient = Objects.requireNonNull(jdbcClient, "jdbcClient");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.requiresNew = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** Transitions an existing Mock PSP payment transaction to {@code SUCCEEDED} immediately. */
    public void forcePaymentSucceeded(String paymentId) {
        Objects.requireNonNull(paymentId, "paymentId");
        Instant now = nowMicros();
        requiresNew.executeWithoutResult(status -> jdbcClient.sql("""
                UPDATE mercato_mock_psp.transactions
                SET status = 'SUCCEEDED',
                    failure_code = NULL,
                    resolve_at = NULL,
                    resolved_status = NULL,
                    resolved_failure_code = NULL,
                    processed_at = COALESCE(processed_at, :now),
                    updated_at = :now
                WHERE kind = 'PAYMENT' AND merchant_reference = :paymentId
                """)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .param("paymentId", paymentId)
                .update());
    }

    /** Transitions an existing Mock PSP payment transaction to {@code FAILED} with the given code. */
    public void forcePaymentFailed(String paymentId, PaymentFailureCode failureCode) {
        Objects.requireNonNull(paymentId, "paymentId");
        Objects.requireNonNull(failureCode, "failureCode");
        Instant now = nowMicros();
        requiresNew.executeWithoutResult(status -> jdbcClient.sql("""
                UPDATE mercato_mock_psp.transactions
                SET status = 'FAILED',
                    failure_code = :failureCode,
                    resolve_at = NULL,
                    resolved_status = NULL,
                    resolved_failure_code = NULL,
                    processed_at = COALESCE(processed_at, :now),
                    updated_at = :now
                WHERE kind = 'PAYMENT' AND merchant_reference = :paymentId
                """)
                .param("failureCode", failureCode.name())
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .param("paymentId", paymentId)
                .update());
    }

    /** Sets an existing Mock PSP payment transaction to remain {@code PROCESSING} indefinitely until changed. */
    public void forcePaymentProcessing(String paymentId) {
        Objects.requireNonNull(paymentId, "paymentId");
        Instant now = nowMicros();
        requiresNew.executeWithoutResult(status -> jdbcClient.sql("""
                UPDATE mercato_mock_psp.transactions
                SET status = 'PROCESSING',
                    failure_code = NULL,
                    resolve_at = NULL,
                    resolved_status = NULL,
                    resolved_failure_code = NULL,
                    processed_at = NULL,
                    updated_at = :now
                WHERE kind = 'PAYMENT' AND merchant_reference = :paymentId
                """)
                .param("now", OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                .param("paymentId", paymentId)
                .update());
    }

    /** Configures how many refund attempts for {@code paymentId} should fail before succeeding. */
    public void setRefundFailureCount(String paymentId, int failCount) {
        Objects.requireNonNull(paymentId, "paymentId");
        if (failCount < 0) {
            throw new IllegalArgumentException("failCount must be >= 0, got " + failCount);
        }
        refundFailureCounts.put(paymentId, failCount);
    }

    OptionalInt refundFailureCountOverride(String paymentId) {
        Integer count = refundFailureCounts.get(paymentId);
        return count == null ? OptionalInt.empty() : OptionalInt.of(count);
    }

    public void setWebhooksPaused(boolean paused) {
        webhooksPaused.set(paused);
    }

    public boolean isWebhooksPaused() {
        return webhooksPaused.get();
    }

    public void setSettlementPageSize(int pageSize) {
        if (pageSize < 1) {
            throw new IllegalArgumentException("pageSize must be >= 1, got " + pageSize);
        }
        settlementPageSize.set(pageSize);
    }

    int settlementPageSize() {
        return settlementPageSize.get();
    }

    public long chargeCallCount() {
        return callCount("CHARGE");
    }

    public long chargeCallCount(String paymentId) {
        return callCount("CHARGE", paymentId);
    }

    public long refundCallCount() {
        return callCount("REFUND");
    }

    public long refundCallCount(String refundId) {
        return callCount("REFUND", refundId);
    }

    public long callCount(String operation) {
        Objects.requireNonNull(operation, "operation");
        Long count = requiresNew.execute(status -> jdbcClient.sql("""
                SELECT count(*) FROM mercato_mock_psp.calls WHERE operation = :operation
                """)
                .param("operation", operation)
                .query(Long.class)
                .single());
        return count == null ? 0L : count;
    }

    public long callCount(String operation, String merchantReference) {
        Objects.requireNonNull(operation, "operation");
        Objects.requireNonNull(merchantReference, "merchantReference");
        Long count = requiresNew.execute(status -> jdbcClient.sql("""
                SELECT count(*) FROM mercato_mock_psp.calls
                WHERE operation = :operation AND merchant_reference = :merchantReference
                """)
                .param("operation", operation)
                .param("merchantReference", merchantReference)
                .query(Long.class)
                .single());
        return count == null ? 0L : count;
    }

    public long pendingWebhookDeliveryCount() {
        Long count = requiresNew.execute(status -> jdbcClient.sql("""
                SELECT count(*) FROM mercato_mock_psp.webhook_deliveries WHERE status = 'PENDING'
                """)
                .query(Long.class)
                .single());
        return count == null ? 0L : count;
    }

    public void resetOverrides() {
        webhooksPaused.set(false);
        settlementPageSize.set(DEFAULT_SETTLEMENT_PAGE_SIZE);
        refundFailureCounts.clear();
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

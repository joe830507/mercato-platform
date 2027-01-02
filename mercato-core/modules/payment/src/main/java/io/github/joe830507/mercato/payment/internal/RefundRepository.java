package io.github.joe830507.mercato.payment.internal;

import static io.github.joe830507.mercato.payment.internal.jooq.Tables.PAYMENTS;
import static io.github.joe830507.mercato.payment.internal.jooq.Tables.REFUNDS;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jooq.DSLContext;
import org.jooq.impl.DSL;
import org.springframework.stereotype.Repository;

/**
 * Data access for {@code mercato_payment.refunds} and the parent {@code mercato_payment.payments}
 * row needed for refund creation and execution. All timestamps are supplied by the caller's injected
 * {@code Clock}; no SQL {@code NOW()} or {@code CURRENT_TIMESTAMP} is used.
 */
@Repository
class RefundRepository {

    private final DSLContext dsl;

    RefundRepository(DSLContext dsl) {
        this.dsl = dsl;
    }

    record PaymentForRefund(
            String paymentId,
            String checkoutId,
            String provider,
            long amountMinor,
            String currency,
            String status,
            String providerTransactionId) {
    }

    record DueRefundRow(
            String refundId,
            String paymentId,
            String checkoutId,
            String orderId,
            String provider,
            long amountMinor,
            String currency,
            String status,
            int attemptCount,
            boolean autoRetry,
            Instant lastAttemptAt,
            Instant nextAttemptAt,
            UUID leaseToken,
            Instant providerAcceptedAt,
            String providerRefundId,
            String paymentTransactionId) {
    }

    record LockedRefundRow(
            String refundId,
            String paymentId,
            String checkoutId,
            String orderId,
            String provider,
            long amountMinor,
            String currency,
            String status,
            int attemptCount,
            boolean autoRetry,
            Instant lastAttemptAt,
            Instant nextAttemptAt,
            UUID leaseToken,
            Instant providerAcceptedAt,
            String lastFailureCode,
            String reviewReason,
            String settlementMethod,
            String providerRefundId,
            Instant providerProcessedAt,
            Instant completedAt) {
    }

    record RefundBacklogSnapshot(long manualReviewCount, Optional<Instant> oldestUnfinishedCreatedAt) {
    }

    /** Bounds every wait of a write transaction: lock 3s, statement 5s, whole transaction 10s. */
    void limitWaits() {
        dsl.fetch("""
                SELECT set_config('lock_timeout', '3s', true),
                       set_config('statement_timeout', '5s', true),
                       set_config('transaction_timeout', '10s', true)
                """);
    }

    /** Bounds a read-only query transaction: statement 5s, whole transaction 10s. */
    void limitQueryWait() {
        dsl.fetch("""
                SELECT set_config('statement_timeout', '5s', true),
                       set_config('transaction_timeout', '10s', true)
                """);
    }

    Optional<PaymentForRefund> lockPaymentForRefund(String paymentId) {
        return dsl.select(
                        PAYMENTS.PAYMENT_ID,
                        PAYMENTS.CHECKOUT_ID,
                        PAYMENTS.PROVIDER,
                        PAYMENTS.AMOUNT_MINOR,
                        PAYMENTS.CURRENCY,
                        PAYMENTS.STATUS,
                        PAYMENTS.PROVIDER_TRANSACTION_ID)
                .from(PAYMENTS)
                .where(PAYMENTS.PAYMENT_ID.eq(paymentId))
                .forUpdate()
                .fetchOptional(r -> new PaymentForRefund(
                        r.value1(),
                        r.value2(),
                        r.value3(),
                        r.value4(),
                        r.value5(),
                        r.value6(),
                        r.value7()));
    }

    /**
     * Inserts a new {@code PENDING} refund row idempotently per {@code payment_id}.
     *
     * @return {@code true} if inserted, {@code false} if a refund for this payment already exists
     */
    boolean insertPendingRefund(
            String refundId,
            String paymentId,
            String checkoutId,
            String orderId,
            String provider,
            long amountMinor,
            String currency,
            String reasonCode,
            Instant now) {
        int inserted = dsl.insertInto(REFUNDS)
                .set(REFUNDS.REFUND_ID, refundId)
                .set(REFUNDS.PAYMENT_ID, paymentId)
                .set(REFUNDS.CHECKOUT_ID, checkoutId)
                .set(REFUNDS.ORDER_ID, orderId)
                .set(REFUNDS.PROVIDER, provider)
                .set(REFUNDS.AMOUNT_MINOR, amountMinor)
                .set(REFUNDS.CURRENCY, currency)
                .set(REFUNDS.REASON_CODE, reasonCode)
                .set(REFUNDS.STATUS, "PENDING")
                .set(REFUNDS.ATTEMPT_COUNT, 0)
                .set(REFUNDS.AUTO_RETRY, true)
                .set(REFUNDS.NEXT_ATTEMPT_AT, now)
                .set(REFUNDS.CREATED_AT, now)
                .set(REFUNDS.UPDATED_AT, now)
                .onConflict(REFUNDS.PAYMENT_ID)
                .doNothing()
                .execute();
        return inserted > 0;
    }

    /**
     * Locks one due refund row belonging to {@code provider} using {@code FOR UPDATE OF refunds SKIP LOCKED}.
     * The joined {@code payments} row is read without locking so lock order stays strictly on {@code refunds}.
     */
    Optional<DueRefundRow> lockOneDueRefund(String provider, Instant now) {
        return dsl.select(
                        REFUNDS.REFUND_ID,
                        REFUNDS.PAYMENT_ID,
                        REFUNDS.CHECKOUT_ID,
                        REFUNDS.ORDER_ID,
                        REFUNDS.PROVIDER,
                        REFUNDS.AMOUNT_MINOR,
                        REFUNDS.CURRENCY,
                        REFUNDS.STATUS,
                        REFUNDS.ATTEMPT_COUNT,
                        REFUNDS.AUTO_RETRY,
                        REFUNDS.LAST_ATTEMPT_AT,
                        REFUNDS.NEXT_ATTEMPT_AT,
                        REFUNDS.LEASE_TOKEN,
                        REFUNDS.PROVIDER_ACCEPTED_AT,
                        REFUNDS.PROVIDER_REFUND_ID,
                        PAYMENTS.PROVIDER_TRANSACTION_ID)
                .from(REFUNDS)
                .join(PAYMENTS).on(PAYMENTS.PAYMENT_ID.eq(REFUNDS.PAYMENT_ID))
                .where(REFUNDS.PROVIDER.eq(provider))
                .and(REFUNDS.STATUS.in("PENDING", "PROCESSING"))
                .and(REFUNDS.NEXT_ATTEMPT_AT.le(now))
                .orderBy(REFUNDS.NEXT_ATTEMPT_AT.asc(), REFUNDS.REFUND_ID.asc())
                .limit(1)
                .forUpdate()
                .of(REFUNDS)
                .skipLocked()
                .fetchOptional(r -> new DueRefundRow(
                        r.value1(),
                        r.value2(),
                        r.value3(),
                        r.value4(),
                        r.value5(),
                        r.value6(),
                        r.value7(),
                        r.value8(),
                        r.value9(),
                        r.value10(),
                        r.value11(),
                        r.value12(),
                        r.value13(),
                        r.value14(),
                        r.value15(),
                        r.value16()));
    }

    void updateClaimedRefund(
            String refundId,
            int attemptCount,
            Instant lastAttemptAt,
            Instant leaseUntil,
            UUID leaseToken,
            Instant now) {
        dsl.update(REFUNDS)
                .set(REFUNDS.STATUS, "PROCESSING")
                .set(REFUNDS.ATTEMPT_COUNT, attemptCount)
                .set(REFUNDS.LAST_ATTEMPT_AT, lastAttemptAt)
                .set(REFUNDS.NEXT_ATTEMPT_AT, leaseUntil)
                .set(REFUNDS.LEASE_TOKEN, leaseToken)
                .set(REFUNDS.UPDATED_AT, now)
                .where(REFUNDS.REFUND_ID.eq(refundId))
                .execute();
    }

    Optional<LockedRefundRow> lockRefundById(String refundId) {
        return dsl.select(
                        REFUNDS.REFUND_ID,
                        REFUNDS.PAYMENT_ID,
                        REFUNDS.CHECKOUT_ID,
                        REFUNDS.ORDER_ID,
                        REFUNDS.PROVIDER,
                        REFUNDS.AMOUNT_MINOR,
                        REFUNDS.CURRENCY,
                        REFUNDS.STATUS,
                        REFUNDS.ATTEMPT_COUNT,
                        REFUNDS.AUTO_RETRY,
                        REFUNDS.LAST_ATTEMPT_AT,
                        REFUNDS.NEXT_ATTEMPT_AT,
                        REFUNDS.LEASE_TOKEN,
                        REFUNDS.PROVIDER_ACCEPTED_AT,
                        REFUNDS.LAST_FAILURE_CODE,
                        REFUNDS.REVIEW_REASON,
                        REFUNDS.SETTLEMENT_METHOD,
                        REFUNDS.PROVIDER_REFUND_ID,
                        REFUNDS.PROVIDER_PROCESSED_AT,
                        REFUNDS.COMPLETED_AT)
                .from(REFUNDS)
                .where(REFUNDS.REFUND_ID.eq(refundId))
                .forUpdate()
                .fetchOptional(r -> new LockedRefundRow(
                        r.value1(),
                        r.value2(),
                        r.value3(),
                        r.value4(),
                        r.value5(),
                        r.value6(),
                        r.value7(),
                        r.value8(),
                        r.value9(),
                        r.value10(),
                        r.value11(),
                        r.value12(),
                        r.value13(),
                        r.value14(),
                        r.value15(),
                        r.value16(),
                        r.value17(),
                        r.value18(),
                        r.value19(),
                        r.value20()));
    }

    void markSucceededByProvider(
            String refundId,
            String providerRefundId,
            Instant providerProcessedAt,
            Instant completedAt,
            Instant now) {
        dsl.update(REFUNDS)
                .set(REFUNDS.STATUS, "SUCCEEDED")
                .setNull(REFUNDS.NEXT_ATTEMPT_AT)
                .setNull(REFUNDS.LEASE_TOKEN)
                .set(REFUNDS.SETTLEMENT_METHOD, "PROVIDER")
                .set(REFUNDS.PROVIDER_REFUND_ID, providerRefundId)
                .set(REFUNDS.PROVIDER_PROCESSED_AT, providerProcessedAt)
                .set(REFUNDS.COMPLETED_AT, completedAt)
                .set(REFUNDS.UPDATED_AT, now)
                .where(REFUNDS.REFUND_ID.eq(refundId))
                .execute();
    }

    void markProcessingPoll(
            String refundId,
            int attemptCount,
            Instant providerAcceptedAt,
            String providerRefundId,
            Instant nextPollAt,
            Instant now) {
        dsl.update(REFUNDS)
                .set(REFUNDS.ATTEMPT_COUNT, attemptCount)
                .set(REFUNDS.PROVIDER_ACCEPTED_AT, providerAcceptedAt)
                .set(REFUNDS.PROVIDER_REFUND_ID, providerRefundId)
                .set(REFUNDS.NEXT_ATTEMPT_AT, nextPollAt)
                .setNull(REFUNDS.LEASE_TOKEN)
                .set(REFUNDS.UPDATED_AT, now)
                .where(REFUNDS.REFUND_ID.eq(refundId))
                .execute();
    }

    void scheduleRetry(
            String refundId,
            Instant nextAttemptAt,
            String failureCode,
            Instant now) {
        dsl.update(REFUNDS)
                .set(REFUNDS.NEXT_ATTEMPT_AT, nextAttemptAt)
                .setNull(REFUNDS.LEASE_TOKEN)
                .setNull(REFUNDS.PROVIDER_ACCEPTED_AT)
                .set(REFUNDS.LAST_FAILURE_CODE, failureCode)
                .set(REFUNDS.UPDATED_AT, now)
                .where(REFUNDS.REFUND_ID.eq(refundId))
                .execute();
    }

    void markManualReview(
            String refundId,
            int attemptCount,
            Instant providerAcceptedAt,
            String providerRefundId,
            String failureCode,
            Instant now) {
        dsl.update(REFUNDS)
                .set(REFUNDS.STATUS, "MANUAL_REVIEW")
                .set(REFUNDS.ATTEMPT_COUNT, attemptCount)
                .set(REFUNDS.AUTO_RETRY, false)
                .setNull(REFUNDS.NEXT_ATTEMPT_AT)
                .setNull(REFUNDS.LEASE_TOKEN)
                .set(REFUNDS.PROVIDER_ACCEPTED_AT, providerAcceptedAt)
                .set(REFUNDS.PROVIDER_REFUND_ID, providerRefundId)
                .set(REFUNDS.LAST_FAILURE_CODE, failureCode)
                .set(REFUNDS.UPDATED_AT, now)
                .where(REFUNDS.REFUND_ID.eq(refundId))
                .execute();
    }

    void flagPostSuccessReview(
            String refundId,
            String reviewReason,
            String providerRefundId,
            Instant providerProcessedAt,
            Instant now) {
        var update = dsl.update(REFUNDS)
                .set(REFUNDS.REVIEW_REASON, reviewReason)
                .set(REFUNDS.UPDATED_AT, now);
        if (providerRefundId != null) {
            update = update.set(REFUNDS.PROVIDER_REFUND_ID, providerRefundId);
        }
        if (providerProcessedAt != null) {
            update = update.set(REFUNDS.PROVIDER_PROCESSED_AT, providerProcessedAt);
        }
        update.where(REFUNDS.REFUND_ID.eq(refundId)).execute();
    }

    RefundBacklogSnapshot readBacklogSnapshot() {
        long manualReview = dsl.selectCount()
                .from(REFUNDS)
                .where(REFUNDS.STATUS.eq("MANUAL_REVIEW"))
                .fetchOptional(0, Long.class)
                .orElse(0L);
        Instant oldestUnfinished = dsl.select(DSL.min(REFUNDS.CREATED_AT))
                .from(REFUNDS)
                .where(REFUNDS.STATUS.in(List.of("PENDING", "PROCESSING")))
                .fetchOptional(0, Instant.class)
                .orElse(null);
        return new RefundBacklogSnapshot(manualReview, Optional.ofNullable(oldestUnfinished));
    }
}

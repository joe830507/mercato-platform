package io.github.joe830507.mercato.payment.internal;

import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.eventenvelope.UuidV7Generator;
import io.github.joe830507.mercato.libs.observability.CorrelationId;
import io.github.joe830507.mercato.libs.outbox.NonRetryableEventException;
import io.github.joe830507.mercato.libs.outbox.OutboxWriter;
import io.github.joe830507.mercato.payment.internal.RefundEventContracts.RefundCompletedEventData;
import io.github.joe830507.mercato.payment.internal.RefundEventContracts.RefundLastFailureCode;
import io.github.joe830507.mercato.payment.internal.RefundEventContracts.RefundReasonCode;
import io.github.joe830507.mercato.payment.internal.gateway.RefundResult;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Single entry point for all state mutations on {@code mercato_payment.refunds}
 * (docs/design/payment.md §1.3, §3.2, §6.1, §6.2).
 *
 * <p>Never invokes {@code PaymentGateway} inside a transaction. Every transaction bounds waits
 * via {@link RefundRepository#limitWaits()} and writes {@code mercato.payment.refund_completed}
 * atomically with transitioning a refund to {@code SUCCEEDED}.
 */
@Service
class RefundStateService {

    private static final Logger log = LoggerFactory.getLogger(RefundStateService.class);
    static final Duration PROCESSING_POLL_INTERVAL = Duration.ofMinutes(10);

    private static final String REVIEW_AMOUNT_MISMATCH = "AMOUNT_MISMATCH";
    private static final String REVIEW_PROVIDER_SUCCESS_AFTER_MANUAL = "PROVIDER_SUCCESS_AFTER_MANUAL";
    private static final String REVIEW_FAILED_AFTER_SUCCESS = "FAILED_AFTER_SUCCESS";

    enum ClaimMode {
        /** Pre-claim status was PENDING: first attempt, send refund directly after lease check. */
        DIRECT_REFUND,
        /** Pre-claim status was PROCESSING with attempts left: query first, then refund if NotFound/Failed. */
        QUERY_THEN_REFUND,
        /** Attempts exhausted on prior crash, or admin retry takeover/pending poll: query only, never send refund. */
        QUERY_ONLY
    }

    record ClaimedRefund(
            String refundId,
            String paymentId,
            String checkoutId,
            String provider,
            long amountMinor,
            String currency,
            String paymentTransactionId,
            String providerRefundId,
            UUID leaseToken,
            Instant leaseUntil,
            ClaimMode mode,
            boolean attemptIncremented) {
    }

    private final RefundRepository repository;
    private final OutboxWriter outboxWriter;
    private final PaymentProperties properties;
    private final PaymentRefundMetrics metrics;
    private final Clock clock;
    private final UuidV7Generator idGenerator;
    private final TransactionTemplate requiresNewTx;

    RefundStateService(
            RefundRepository repository,
            OutboxWriter outboxWriter,
            PaymentProperties properties,
            PaymentRefundMetrics metrics,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.repository = Objects.requireNonNull(repository, "repository");
        this.outboxWriter = Objects.requireNonNull(outboxWriter, "outboxWriter");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.idGenerator = new UuidV7Generator(this.clock);
        this.requiresNewTx = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager"));
        this.requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Validates the parent payment and inserts a {@code PENDING} refund inside the caller's active
     * consumer transaction (after {@link RefundRepository#limitWaits()} and {@code InboxGuard}).
     *
     * @throws NonRetryableEventException if payment is missing, not SUCCEEDED, or mismatched
     */
    void createPendingRefundFromCommand(
            String paymentId,
            String checkoutId,
            String orderId,
            long amountMinor,
            String currency,
            RefundReasonCode reasonCode) {
        RefundRepository.PaymentForRefund payment = repository.lockPaymentForRefund(paymentId)
                .orElseThrow(() -> new NonRetryableEventException(
                        "Refund command rejected: payment not found, paymentId=" + paymentId));

        if (!"SUCCEEDED".equals(payment.status())) {
            throw new NonRetryableEventException(
                    "Refund command rejected: payment is not SUCCEEDED, paymentId=" + paymentId
                            + ", status=" + payment.status());
        }
        if (!payment.checkoutId().equals(checkoutId)
                || payment.amountMinor() != amountMinor
                || !payment.currency().equals(currency)) {
            throw new NonRetryableEventException(
                    "Refund command rejected: payment snapshot mismatch, paymentId=" + paymentId);
        }

        Instant now = nowMicros();
        String refundId = "rfd_" + idGenerator.generate().toString().replace("-", "");
        boolean inserted = repository.insertPendingRefund(
                refundId,
                paymentId,
                checkoutId,
                orderId,
                payment.provider(),
                amountMinor,
                currency,
                reasonCode.name(),
                now);
        if (!inserted) {
            log.info("Refund already exists for paymentId={}, skipping duplicate command", paymentId);
        }
    }

    /**
     * Claims at most one due refund for {@code activeProvider} in a short transaction, recording its
     * pre-claim status and acquiring a fresh lease.
     */
    Optional<ClaimedRefund> claimDueRefund(String activeProvider) {
        return inRequiresNew(tx -> {
            Instant now = nowMicros();
            Optional<RefundRepository.DueRefundRow> dueOpt = repository.lockOneDueRefund(activeProvider, now);
            if (dueOpt.isEmpty()) {
                return Optional.empty();
            }

            RefundRepository.DueRefundRow row = dueOpt.get();
            int maxAttempts = 1 + properties.refund().retryDelays().size();
            ClaimMode mode;
            boolean incrementAttempt;

            if ("PENDING".equals(row.status())) {
                mode = ClaimMode.DIRECT_REFUND;
                incrementAttempt = true;
            } else if (row.autoRetry()) {
                if (row.attemptCount() < maxAttempts) {
                    mode = ClaimMode.QUERY_THEN_REFUND;
                    incrementAttempt = true;
                } else {
                    // Exhausted attempts on a prior crash: query only, do not send refund or increment attempts.
                    mode = ClaimMode.QUERY_ONLY;
                    incrementAttempt = false;
                }
            } else {
                // Admin retry (auto_retry = false):
                // Only the initial unleased claim (lease_token == null && provider_accepted_at == null)
                // may send a refund; any crash takeover or subsequent processing poll is query-only.
                if (row.leaseToken() == null && row.providerAcceptedAt() == null) {
                    mode = ClaimMode.QUERY_THEN_REFUND;
                    incrementAttempt = true;
                } else {
                    mode = ClaimMode.QUERY_ONLY;
                    incrementAttempt = false;
                }
            }

            int updatedAttemptCount = incrementAttempt ? row.attemptCount() + 1 : row.attemptCount();
            Instant updatedLastAttemptAt = incrementAttempt ? now : row.lastAttemptAt();
            UUID leaseToken = UUID.randomUUID();
            Instant leaseUntil = now.plus(properties.refund().lease());

            repository.updateClaimedRefund(
                    row.refundId(),
                    updatedAttemptCount,
                    updatedLastAttemptAt,
                    leaseUntil,
                    leaseToken,
                    now);

            return Optional.of(new ClaimedRefund(
                    row.refundId(),
                    row.paymentId(),
                    row.checkoutId(),
                    row.provider(),
                    row.amountMinor(),
                    row.currency(),
                    row.paymentTransactionId(),
                    row.providerRefundId(),
                    leaseToken,
                    leaseUntil,
                    mode,
                    incrementAttempt));
        });
    }

    /**
     * Records the result of a gateway call in a short transaction.
     *
     * <p>Per §3.2: {@link RefundResult.Succeeded} (with matching amount/currency) does not require
     * holding the active lease; failure/processing/indeterminate outcomes require the lease token
     * to still match.
     */
    void recordOutcome(ClaimedRefund claimed, RefundResult result) {
        Objects.requireNonNull(claimed, "claimed");
        Objects.requireNonNull(result, "result");

        inRequiresNew(tx -> {
            Instant now = nowMicros();
            Optional<RefundRepository.LockedRefundRow> lockedOpt = repository.lockRefundById(claimed.refundId());
            if (lockedOpt.isEmpty()) {
                log.warn("Refund vanished before recording outcome: refundId={}", claimed.refundId());
                return null;
            }
            RefundRepository.LockedRefundRow row = lockedOpt.get();

            switch (result) {
                case RefundResult.Succeeded succeeded -> handleSucceeded(claimed, row, succeeded, now);
                case RefundResult.Processing processing -> handleProcessing(claimed, row, processing, now);
                case RefundResult.Failed failed -> handleFailure(
                        claimed, row, RefundLastFailureCode.fromGatewayCode(failed.code()), now);
                case RefundResult.Indeterminate indeterminate -> handleFailure(
                        claimed, row, RefundLastFailureCode.PROVIDER_INDETERMINATE, now);
                case RefundResult.NotFound ignored -> handleFailure(
                        claimed, row, RefundLastFailureCode.NOT_PROCESSED, now);
            }
            return null;
        });
    }

    private void handleSucceeded(
            ClaimedRefund claimed,
            RefundRepository.LockedRefundRow row,
            RefundResult.Succeeded succeeded,
            Instant now) {
        boolean amountMatches = succeeded.amountMinor() == row.amountMinor()
                && succeeded.currency().equals(row.currency());

        if (!amountMatches) {
            if (!holdsLease(row, claimed.leaseToken())) {
                metrics.recordRefundResult("lease_lost");
                return;
            }
            log.error("Refund amount/currency mismatch from provider: refundId={}, paymentId={}, "
                            + "expectedAmount={}, expectedCurrency={}, providerAmount={}, providerCurrency={}",
                    row.refundId(), row.paymentId(), row.amountMinor(), row.currency(),
                    succeeded.amountMinor(), succeeded.currency());
            repository.markManualReview(
                    row.refundId(),
                    row.attemptCount(),
                    row.providerAcceptedAt(),
                    succeeded.providerRefundId(),
                    RefundLastFailureCode.AMOUNT_MISMATCH.name(),
                    now);
            metrics.recordRefundResult("manual_review");
            metrics.recordReview(REVIEW_AMOUNT_MISMATCH);
            return;
        }

        // Success is a fact: does NOT check lease token.
        if ("SUCCEEDED".equals(row.status())) {
            if ("MANUAL".equals(row.settlementMethod()) && row.reviewReason() == null) {
                log.error("ALERT: Provider confirmed refund after manual settlement (potential double refund): "
                                + "refundId={}, paymentId={}, checkoutId={}, providerRefundId={}",
                        row.refundId(), row.paymentId(), row.checkoutId(), succeeded.providerRefundId());
                repository.flagPostSuccessReview(
                        row.refundId(),
                        REVIEW_PROVIDER_SUCCESS_AFTER_MANUAL,
                        succeeded.providerRefundId(),
                        succeeded.processedAt().truncatedTo(ChronoUnit.MICROS),
                        now);
                metrics.recordReview(REVIEW_PROVIDER_SUCCESS_AFTER_MANUAL);
            }
            return;
        }

        Instant providerProcessedAt = succeeded.processedAt().truncatedTo(ChronoUnit.MICROS);
        repository.markSucceededByProvider(
                row.refundId(),
                succeeded.providerRefundId(),
                providerProcessedAt,
                now,
                now);
        writeRefundCompletedEvent(row, now);
        metrics.recordRefundResult("completed");
    }

    private void handleProcessing(
            ClaimedRefund claimed,
            RefundRepository.LockedRefundRow row,
            RefundResult.Processing processing,
            Instant now) {
        if (!holdsLease(row, claimed.leaseToken())) {
            metrics.recordRefundResult("lease_lost");
            return;
        }

        int refundedAttemptCount = claimed.attemptIncremented()
                ? Math.max(0, row.attemptCount() - 1)
                : row.attemptCount();
        Instant acceptedAt = row.providerAcceptedAt() != null ? row.providerAcceptedAt() : now;
        Instant pendingDeadline = acceptedAt.plus(properties.refund().pendingMax());

        if (!now.isBefore(pendingDeadline)) {
            log.error("Refund stayed PROCESSING beyond pending-max ({}): refundId={}, paymentId={}, acceptedAt={}",
                    properties.refund().pendingMax(), row.refundId(), row.paymentId(), acceptedAt);
            repository.markManualReview(
                    row.refundId(),
                    refundedAttemptCount,
                    acceptedAt,
                    processing.providerRefundId(),
                    RefundLastFailureCode.PENDING_TIMEOUT.name(),
                    now);
            metrics.recordRefundResult("manual_review");
            return;
        }

        repository.markProcessingPoll(
                row.refundId(),
                refundedAttemptCount,
                acceptedAt,
                processing.providerRefundId(),
                now.plus(PROCESSING_POLL_INTERVAL),
                now);
    }

    /**
     * Handles an asynchronous provider {@code refund.failed} notification (reserved for PAY6 webhooks).
     *
     * <p>Per §5.4: refund failure notifications never alter unfinished refund status (the worker will
     * query on its own). The only exception is a refund already {@code SUCCEEDED} via {@code PROVIDER},
     * which is flagged {@code FAILED_AFTER_SUCCESS} with a highest-priority alert and no second event.
     */
    void recordProviderFailureNotification(String refundId, String providerFailureCode) {
        Objects.requireNonNull(refundId, "refundId");
        inRequiresNew(tx -> {
            Instant now = nowMicros();
            Optional<RefundRepository.LockedRefundRow> lockedOpt = repository.lockRefundById(refundId);
            if (lockedOpt.isEmpty()) {
                return null;
            }
            RefundRepository.LockedRefundRow row = lockedOpt.get();
            if ("SUCCEEDED".equals(row.status())
                    && "PROVIDER".equals(row.settlementMethod())
                    && row.reviewReason() == null) {
                log.error("ALERT: Provider reported refund failure after prior success: "
                                + "refundId={}, paymentId={}, checkoutId={}, failureCode={}",
                        row.refundId(), row.paymentId(), row.checkoutId(), providerFailureCode);
                repository.flagPostSuccessReview(row.refundId(), REVIEW_FAILED_AFTER_SUCCESS, null, null, now);
                metrics.recordReview(REVIEW_FAILED_AFTER_SUCCESS);
            }
            return null;
        });
    }

    private void handleFailure(
            ClaimedRefund claimed,
            RefundRepository.LockedRefundRow row,
            RefundLastFailureCode failureCode,
            Instant now) {
        // An executor that has lost its lease must never mutate or flag the refund (even if SUCCEEDED).
        if (!holdsLease(row, claimed.leaseToken())) {
            metrics.recordRefundResult("lease_lost");
            return;
        }

        List<Duration> retryDelays = properties.refund().retryDelays();
        boolean canAutoRetry = row.autoRetry()
                && claimed.mode() != ClaimMode.QUERY_ONLY
                && row.attemptCount() >= 1
                && row.attemptCount() <= retryDelays.size();

        if (canAutoRetry) {
            Duration delay = retryDelays.get(row.attemptCount() - 1);
            repository.scheduleRetry(row.refundId(), now.plus(delay), failureCode.name(), now);
            metrics.recordRefundResult("retry");
            return;
        }

        log.error("Refund moved to MANUAL_REVIEW: refundId={}, paymentId={}, checkoutId={}, "
                        + "attemptCount={}, failureCode={}",
                row.refundId(), row.paymentId(), row.checkoutId(), row.attemptCount(), failureCode);
        repository.markManualReview(
                row.refundId(),
                row.attemptCount(),
                row.providerAcceptedAt(),
                row.providerRefundId(),
                failureCode.name(),
                now);
        metrics.recordRefundResult("manual_review");
    }

    private void writeRefundCompletedEvent(RefundRepository.LockedRefundRow row, Instant completedAt) {
        RefundCompletedEventData data = new RefundCompletedEventData(
                row.refundId(),
                row.paymentId(),
                row.checkoutId(),
                row.amountMinor(),
                row.currency(),
                completedAt);

        EventEnvelope<RefundCompletedEventData> envelope = EventEnvelope.<RefundCompletedEventData>builder()
                .eventId(idGenerator.generate())
                .eventType(RefundEventContracts.REFUND_COMPLETED_EVENT_TYPE)
                .schemaVersion(RefundEventContracts.SCHEMA_VERSION)
                .source(RefundEventContracts.SOURCE)
                .occurredAt(completedAt)
                .aggregateType(RefundEventContracts.REFUND_AGGREGATE_TYPE)
                .aggregateId(row.refundId())
                .aggregateVersion(RefundEventContracts.AGGREGATE_VERSION)
                .partitionKey(row.checkoutId())
                .checkoutId(row.checkoutId())
                .idempotencyKey(row.refundId() + ":completed")
                .correlationId(CorrelationId.current())
                .data(data)
                .build();

        outboxWriter.write(EventTopics.PAYMENT_EVENTS_V1, envelope);
    }

    private static boolean holdsLease(RefundRepository.LockedRefundRow row, UUID leaseToken) {
        return "PROCESSING".equals(row.status()) && Objects.equals(row.leaseToken(), leaseToken);
    }

    private <T> T inRequiresNew(TransactionCallback<T> work) {
        try {
            return requiresNewTx.execute(tx -> {
                repository.limitWaits();
                return work.doInTransaction(tx);
            });
        } catch (TransactionSystemException ex) {
            if (ex.getApplicationException() instanceof RuntimeException cause) {
                cause.addSuppressed(ex);
                throw cause;
            }
            throw ex;
        }
    }

    private Instant nowMicros() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }
}

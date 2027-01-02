package io.github.joe830507.mercato.payment.internal;

import io.github.joe830507.mercato.libs.observability.CorrelationId;
import io.github.joe830507.mercato.payment.internal.RefundStateService.ClaimMode;
import io.github.joe830507.mercato.payment.internal.RefundStateService.ClaimedRefund;
import io.github.joe830507.mercato.payment.internal.gateway.PaymentGateway;
import io.github.joe830507.mercato.payment.internal.gateway.RefundQuery;
import io.github.joe830507.mercato.payment.internal.gateway.RefundRequest;
import io.github.joe830507.mercato.payment.internal.gateway.RefundResult;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

/**
 * Executes due refunds against the active {@link PaymentGateway} strictly outside any database
 * transaction (docs/design/payment.md §6.2).
 *
 * <p>Enforces:
 * <ul>
 *   <li>At most {@value #MAX_CONCURRENT_EXECUTIONS} concurrent gateway calls per instance.</li>
 *   <li>Pre-claim {@code PENDING} sends directly; all other claims query first.</li>
 *   <li>Pre-send lease expiry check using injected {@link Clock} before every {@code refund} call
 *       (both first send and retry).</li>
 *   <li>Query returning {@code Indeterminate} never proceeds to {@code refund}.</li>
 * </ul>
 */
@Component
@ConditionalOnExpression("!'none'.equals('${mercato.payment.provider:none}')")
class RefundExecutor implements DisposableBean {

    static final int MAX_CONCURRENT_EXECUTIONS = 5;
    static final int MAX_BATCH_PER_ROUND = 50;

    private static final Logger log = LoggerFactory.getLogger(RefundExecutor.class);

    private final PaymentGateway paymentGateway;
    private final RefundStateService refundStateService;
    private final PaymentRefundMetrics metrics;
    private final Clock clock;
    private final ExecutorService workerPool;

    RefundExecutor(
            PaymentGateway paymentGateway,
            RefundStateService refundStateService,
            PaymentRefundMetrics metrics,
            Clock clock) {
        this.paymentGateway = Objects.requireNonNull(paymentGateway, "paymentGateway");
        this.refundStateService = Objects.requireNonNull(refundStateService, "refundStateService");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.clock = Objects.requireNonNull(clock, "clock");
        AtomicInteger threadIndex = new AtomicInteger(1);
        this.workerPool = Executors.newFixedThreadPool(
                MAX_CONCURRENT_EXECUTIONS,
                runnable -> Thread.ofPlatform()
                        .daemon()
                        .name("payment-refund-worker-" + threadIndex.getAndIncrement())
                        .unstarted(runnable));
    }

    /**
     * Claims and processes due refunds for the active provider with up to
     * {@value #MAX_CONCURRENT_EXECUTIONS} concurrent workers.
     *
     * @return number of refunds claimed and processed in this round
     */
    int executeDueRefunds() {
        String provider = paymentGateway.provider();
        Optional<ClaimedRefund> first = refundStateService.claimDueRefund(provider);
        if (first.isEmpty()) {
            return 0;
        }
        AtomicInteger claimedCount = new AtomicInteger(1);
        List<CompletableFuture<Void>> workers = new ArrayList<>(MAX_CONCURRENT_EXECUTIONS);
        workers.add(CompletableFuture.runAsync(() -> {
            processClaimedSafely(first.get());
            drainDueRefunds(provider, claimedCount);
        }, workerPool));
        for (int i = 1; i < MAX_CONCURRENT_EXECUTIONS; i++) {
            workers.add(CompletableFuture.runAsync(() -> drainDueRefunds(provider, claimedCount), workerPool));
        }
        CompletableFuture.allOf(workers.toArray(CompletableFuture[]::new)).join();
        return claimedCount.get();
    }

    private void drainDueRefunds(String provider, AtomicInteger claimedCount) {
        while (claimedCount.get() < MAX_BATCH_PER_ROUND) {
            Optional<ClaimedRefund> claimed = refundStateService.claimDueRefund(provider);
            if (claimed.isEmpty()) {
                return;
            }
            claimedCount.incrementAndGet();
            processClaimedSafely(claimed.get());
        }
    }

    /** Claims and processes at most one due refund synchronously (useful for deterministic tests). */
    boolean processOne() {
        Optional<ClaimedRefund> claimed = refundStateService.claimDueRefund(paymentGateway.provider());
        if (claimed.isEmpty()) {
            return false;
        }
        processClaimed(claimed.get());
        return true;
    }

    /** Claims one due refund without executing it yet (useful for deterministic lease/crash tests). */
    Optional<ClaimedRefund> claimNext() {
        return refundStateService.claimDueRefund(paymentGateway.provider());
    }

    /**
     * Executes the gateway step(s) and records the outcome for an already-claimed refund.
     * Must be called with no active database transaction.
     */
    void processClaimed(ClaimedRefund claimed) {
        Objects.requireNonNull(claimed, "claimed");

        try (MDC.MDCCloseable ignored = MDC.putCloseable(CorrelationId.MDC_KEY, CorrelationId.current())) {
            if (claimed.mode() == ClaimMode.DIRECT_REFUND) {
                if (isLeaseExpired(claimed)) {
                    abandonExpiredLease(claimed, "direct_refund");
                    return;
                }
                RefundResult result = callRefund(claimed);
                refundStateService.recordOutcome(claimed, result);
                return;
            }

            // QUERY_THEN_REFUND or QUERY_ONLY: always query the provider first.
            RefundResult queryResult = paymentGateway.queryRefund(new RefundQuery(
                    claimed.refundId(),
                    claimed.paymentTransactionId(),
                    claimed.providerRefundId()));

            if (claimed.mode() == ClaimMode.QUERY_ONLY) {
                refundStateService.recordOutcome(claimed, queryResult);
                return;
            }

            // QUERY_THEN_REFUND:
            // Only NotFound or explicit Failed may proceed to send refund; Succeeded, Processing,
            // and Indeterminate are recorded directly without calling refund again.
            switch (queryResult) {
                case RefundResult.Succeeded _, RefundResult.Processing _, RefundResult.Indeterminate _ ->
                        refundStateService.recordOutcome(claimed, queryResult);
                case RefundResult.NotFound _, RefundResult.Failed _ -> {
                    if (isLeaseExpired(claimed)) {
                        abandonExpiredLease(claimed, "retry_after_query");
                        return;
                    }
                    RefundResult refundResult = callRefund(claimed);
                    refundStateService.recordOutcome(claimed, refundResult);
                }
            }
        }
    }

    private RefundResult callRefund(ClaimedRefund claimed) {
        return paymentGateway.refund(new RefundRequest(
                claimed.refundId(),
                claimed.paymentId(),
                claimed.paymentTransactionId(),
                claimed.amountMinor(),
                claimed.currency()));
    }

    private boolean isLeaseExpired(ClaimedRefund claimed) {
        Instant now = clock.instant();
        return !now.isBefore(claimed.leaseUntil());
    }

    private void abandonExpiredLease(ClaimedRefund claimed, String phase) {
        log.warn("Refund lease expired before sending refund; abandoning without calling provider: "
                        + "refundId={}, paymentId={}, phase={}, leaseUntil={}",
                claimed.refundId(), claimed.paymentId(), phase, claimed.leaseUntil());
        metrics.recordLeaseLostImmediately();
    }

    private void processClaimedSafely(ClaimedRefund claimed) {
        try (MDC.MDCCloseable ignored = MDC.putCloseable(CorrelationId.MDC_KEY, CorrelationId.current())) {
            try {
                processClaimed(claimed);
            } catch (RuntimeException ex) {
                log.error("Unexpected failure processing refund: refundId={}, paymentId={}, "
                                + "exceptionType={}, sqlState={}",
                        claimed.refundId(), claimed.paymentId(), ex.getClass().getName(), sqlStateOf(ex));
                metrics.recordRefundJobFailed();
            }
        }
    }

    static String sqlStateOf(Throwable ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlEx && sqlEx.getSQLState() != null) {
                return sqlEx.getSQLState();
            }
        }
        return "none";
    }

    @Override
    public void destroy() {
        workerPool.shutdownNow();
    }
}

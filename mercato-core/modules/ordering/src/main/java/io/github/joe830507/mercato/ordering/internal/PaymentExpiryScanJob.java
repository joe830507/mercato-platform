package io.github.joe830507.mercato.ordering.internal;

import io.github.joe830507.mercato.libs.observability.CorrelationId;
import io.github.joe830507.mercato.ordering.internal.OrderRepository.PaymentDueCandidate;
import io.github.joe830507.mercato.ordering.internal.OrderingMetrics.ScanJob;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Periodically expires {@code PENDING_PAYMENT} orders whose 15-minute payment deadline has passed
 * (docs/design/ordering.md Sections 6.2 & 6.3).
 *
 * <ul>
 *   <li>Runs on its own single-thread {@link ThreadPoolTaskScheduler} so it never stalls Outbox Relay.
 *   <li>Paginates unlocked candidates by {@code (payment_deadline_at, order_id)} in batches of 100.
 *   <li>Expires each order in an independent local transaction via {@link OrderStateMachine} with
 *       {@code FOR UPDATE SKIP LOCKED}; a single-order failure logs WARN and does not block later pages.
 *   <li>Never uses SQL {@code NOW()}; all timestamps come from the injected {@link Clock}.
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "mercato.ordering.expiry-scan.enabled", havingValue = "true", matchIfMissing = true)
class PaymentExpiryScanJob implements DisposableBean {

    static final int BATCH_SIZE = 100;

    private static final Logger log = LoggerFactory.getLogger(PaymentExpiryScanJob.class);

    private final OrderRepository repository;
    private final OrderStateMachine stateMachine;
    private final OrderingMetrics metrics;
    private final Clock clock;
    private final Duration interval;
    private final TransactionTemplate readTransaction;
    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();

    PaymentExpiryScanJob(
            OrderRepository repository,
            OrderStateMachine stateMachine,
            OrderingMetrics metrics,
            Clock clock,
            PlatformTransactionManager transactionManager,
            @Value("${mercato.ordering.expiry-scan.interval:10s}") Duration interval
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.stateMachine = Objects.requireNonNull(stateMachine, "stateMachine must not be null");
        this.metrics = Objects.requireNonNull(metrics, "metrics must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.interval = Objects.requireNonNull(interval, "interval must not be null");
        if (interval.isNegative() || interval.isZero()) {
            throw new IllegalArgumentException("mercato.ordering.expiry-scan.interval must be positive");
        }
        this.readTransaction = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
        this.readTransaction.setReadOnly(true);
        this.readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        scheduler.setThreadNamePrefix("ordering-expiry-scan-");
        scheduler.setDaemon(true);
        scheduler.setAwaitTerminationMillis(TimeUnit.SECONDS.toMillis(5));
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        scheduler.initialize();
        scheduler.scheduleWithFixedDelay(this::scanSafely, scheduler.getClock().instant().plus(interval), interval);
    }

    /**
     * Scans all currently overdue {@code PENDING_PAYMENT} orders across pages of {@value #BATCH_SIZE}.
     */
    void scan() {
        Instant now = clock.instant();
        String correlationId = CorrelationId.generate();
        PaymentDueCandidate last = null;
        List<PaymentDueCandidate> page;
        try (MDC.MDCCloseable ignored = MDC.putCloseable(CorrelationId.MDC_KEY, correlationId)) {
            do {
                PaymentDueCandidate cursor = last;
                page = Objects.requireNonNull(readTransaction.execute(tx -> {
                    repository.limitQueryWait();
                    return repository.findPaymentDueCandidates(now, cursor, BATCH_SIZE);
                }));
                if (page.isEmpty()) {
                    break;
                }
                for (PaymentDueCandidate candidate : page) {
                    expireSafely(candidate.orderId(), correlationId);
                }
                last = page.getLast();
            } while (page.size() == BATCH_SIZE && !Thread.currentThread().isInterrupted());
        }
        metrics.scanSucceeded(ScanJob.EXPIRY, clock.instant());
    }

    private void expireSafely(String orderId, String correlationId) {
        try {
            stateMachine.transition(OrderTransitionRequest.paymentTimeout(orderId, correlationId));
        } catch (RuntimeException ex) {
            metrics.scanFailed(ScanJob.EXPIRY);
            log.warn("Payment expiry scan failed for order, will retry next round: order_id={}, error={}",
                    orderId, ex.getMessage(), ex);
        }
    }

    private void scanSafely() {
        try {
            scan();
        } catch (RuntimeException ex) {
            metrics.scanFailed(ScanJob.EXPIRY);
            log.warn("Payment expiry scan round failed: error={}", ex.getMessage(), ex);
        }
    }

    @Override
    public void destroy() {
        scheduler.shutdown();
    }
}

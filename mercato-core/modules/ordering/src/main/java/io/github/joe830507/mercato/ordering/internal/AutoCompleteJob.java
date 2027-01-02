package io.github.joe830507.mercato.ordering.internal;

import io.github.joe830507.mercato.libs.observability.CorrelationId;
import io.github.joe830507.mercato.ordering.internal.OrderRepository.CompletionCandidate;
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

@Component
@ConditionalOnProperty(name = "mercato.ordering.auto-complete.enabled", havingValue = "true", matchIfMissing = true)
class AutoCompleteJob implements DisposableBean {

    static final int BATCH_SIZE = 100;

    private static final Logger log = LoggerFactory.getLogger(AutoCompleteJob.class);

    private final OrderRepository repository;
    private final OrderStateMachine stateMachine;
    private final OrderingMetrics metrics;
    private final Clock clock;
    private final Duration interval;
    private final Duration after;
    private final TransactionTemplate readTransaction;
    private final ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();

    AutoCompleteJob(
            OrderRepository repository,
            OrderStateMachine stateMachine,
            OrderingMetrics metrics,
            Clock clock,
            PlatformTransactionManager transactionManager,
            @Value("${mercato.ordering.auto-complete.interval:10m}") Duration interval,
            @Value("${mercato.ordering.auto-complete.after:7d}") Duration after
    ) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.stateMachine = Objects.requireNonNull(stateMachine, "stateMachine must not be null");
        this.metrics = Objects.requireNonNull(metrics, "metrics must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.interval = Objects.requireNonNull(interval, "interval must not be null");
        if (interval.isNegative() || interval.isZero()) {
            throw new IllegalArgumentException("mercato.ordering.auto-complete.interval must be positive");
        }
        if (after.isZero() || after.isNegative()) {
            throw new IllegalArgumentException("mercato.ordering.auto-complete.after must be positive");
        }
        this.after = after;
        this.readTransaction = new TransactionTemplate(
                Objects.requireNonNull(transactionManager, "transactionManager must not be null"));
        this.readTransaction.setReadOnly(true);
        this.readTransaction.setTimeout(10);
        this.readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        scheduler.setThreadNamePrefix("ordering-auto-complete-");
        scheduler.setDaemon(true);
        scheduler.setAwaitTerminationMillis(TimeUnit.SECONDS.toMillis(5));
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        scheduler.initialize();
        scheduler.scheduleWithFixedDelay(this::scanSafely, scheduler.getClock().instant().plus(interval), interval);
    }

    void scan() {
        Instant cutoff = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS).minus(after);
        String correlationId = CorrelationId.generate();
        CompletionCandidate last = null;
        List<CompletionCandidate> page;
        try (MDC.MDCCloseable ignored = MDC.putCloseable(CorrelationId.MDC_KEY, correlationId)) {
            do {
                CompletionCandidate cursor = last;
                page = Objects.requireNonNull(readTransaction.execute(tx -> {
                    repository.limitQueryWait();
                    return repository.findCompletionCandidates(cutoff, cursor, BATCH_SIZE);
                }));
                if (page.isEmpty()) {
                    break;
                }
                for (CompletionCandidate candidate : page) {
                    completeSafely(candidate.orderId(), correlationId);
                }
                last = page.getLast();
            } while (page.size() == BATCH_SIZE && !Thread.currentThread().isInterrupted());
        }
        metrics.scanSucceeded(ScanJob.AUTO_COMPLETE, clock.instant());
    }

    private void completeSafely(String orderId, String correlationId) {
        try {
            stateMachine.transition(OrderTransitionRequest.autoComplete(orderId, after, correlationId));
        } catch (RuntimeException ex) {
            metrics.scanFailed(ScanJob.AUTO_COMPLETE);
            log.warn("Auto-completion scan failed for order, will retry next round: order_id={} correlation_id={} {}",
                    orderId, correlationId, OrderFailureLog.describe(ex));
        }
    }

    private void scanSafely() {
        try {
            scan();
        } catch (RuntimeException ex) {
            metrics.scanFailed(ScanJob.AUTO_COMPLETE);
            log.warn("Auto-completion scan round failed {}", OrderFailureLog.describe(ex));
        }
    }

    @Override
    public void destroy() {
        scheduler.shutdown();
    }
}

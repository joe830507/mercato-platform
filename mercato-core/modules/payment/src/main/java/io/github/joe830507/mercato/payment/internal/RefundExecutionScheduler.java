package io.github.joe830507.mercato.payment.internal;

import io.github.joe830507.mercato.payment.internal.gateway.PaymentGateway;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Periodically scans for due refunds (default every 5 seconds) when a {@link PaymentGateway} is
 * active ({@code mercato.payment.provider != none}).
 */
@Component
@ConditionalOnExpression("!'none'.equals('${mercato.payment.provider:none}')")
class RefundExecutionScheduler implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(RefundExecutionScheduler.class);

    private final RefundExecutor refundExecutor;
    private final PaymentRefundMetrics metrics;
    private final Clock clock;
    private final Duration scanInterval;
    private final ScheduledExecutorService scheduler;

    RefundExecutionScheduler(
            RefundExecutor refundExecutor,
            PaymentRefundMetrics metrics,
            Clock clock,
            @Value("${mercato.payment.refund.scan-interval:5s}") Duration scanInterval) {
        this.refundExecutor = Objects.requireNonNull(refundExecutor, "refundExecutor");
        this.metrics = Objects.requireNonNull(metrics, "metrics");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.scanInterval = Objects.requireNonNull(scanInterval, "scanInterval");
        if (scanInterval.isZero() || scanInterval.isNegative()) {
            throw new IllegalArgumentException("mercato.payment.refund.scan-interval must be positive");
        }
        this.scheduler = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("payment-refund-scheduler").factory());
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        long delayMs = scanInterval.toMillis();
        scheduler.scheduleWithFixedDelay(this::runRoundSafely, delayMs, delayMs, TimeUnit.MILLISECONDS);
    }

    void runRoundSafely() {
        try {
            refundExecutor.executeDueRefunds();
            metrics.recordRefundJobSucceeded(clock.instant());
        } catch (RuntimeException ex) {
            log.warn("Refund scan round failed: exceptionType={}, sqlState={}",
                    ex.getClass().getName(), RefundExecutor.sqlStateOf(ex));
            metrics.recordRefundJobFailed();
        }
    }

    @Override
    public void destroy() {
        scheduler.shutdownNow();
    }
}

package io.github.joe830507.mercato.payment.internal.gateway;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Instant;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Wraps every {@link PaymentGateway} implementation to enforce non-transactional execution, turn unexpected
 * exceptions into {@link IndeterminateReason#UNEXPECTED}, and record {@code mercato_payment_gateway_calls_seconds}.
 */
public final class GuardedPaymentGateway implements PaymentGateway {

    private static final Logger log = LoggerFactory.getLogger(GuardedPaymentGateway.class);
    private static final String METRIC_NAME = "mercato_payment_gateway_calls_seconds";

    private final PaymentGateway delegate;
    private final MeterRegistry meterRegistry;

    public GuardedPaymentGateway(PaymentGateway delegate, MeterRegistry meterRegistry) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.meterRegistry = meterRegistry;
    }

    @Override
    public String provider() {
        return delegate.provider();
    }

    @Override
    public PaymentResult charge(ChargeRequest request) {
        requireNoActiveTransaction("charge");
        Timer.Sample sample = startTimer();
        PaymentResult result;
        try {
            result = delegate.charge(request);
            if (result == null || result instanceof PaymentResult.NotFound) {
                result = new PaymentResult.Indeterminate(IndeterminateReason.INVALID_RESPONSE);
            }
        } catch (RuntimeException ex) {
            log.warn("Unexpected error during payment gateway call: provider={}, operation=charge, paymentId={}, exceptionType={}",
                    delegate.provider(), request.paymentId(), ex.getClass().getName());
            result = new PaymentResult.Indeterminate(IndeterminateReason.UNEXPECTED);
        }
        stopTimer(sample, "charge", paymentOutcome(result));
        return result;
    }

    @Override
    public PaymentResult queryPayment(PaymentQuery query) {
        requireNoActiveTransaction("query_payment");
        Timer.Sample sample = startTimer();
        PaymentResult result;
        try {
            result = delegate.queryPayment(query);
            if (result == null) {
                result = new PaymentResult.Indeterminate(IndeterminateReason.INVALID_RESPONSE);
            }
        } catch (RuntimeException ex) {
            log.warn("Unexpected error during payment gateway call: provider={}, operation=query_payment, paymentId={}, exceptionType={}",
                    delegate.provider(), query.paymentId(), ex.getClass().getName());
            result = new PaymentResult.Indeterminate(IndeterminateReason.UNEXPECTED);
        }
        stopTimer(sample, "query_payment", paymentOutcome(result));
        return result;
    }

    @Override
    public RefundResult refund(RefundRequest request) {
        requireNoActiveTransaction("refund");
        Timer.Sample sample = startTimer();
        RefundResult result;
        try {
            result = delegate.refund(request);
            if (result == null || result instanceof RefundResult.NotFound) {
                result = new RefundResult.Indeterminate(IndeterminateReason.INVALID_RESPONSE);
            }
        } catch (RuntimeException ex) {
            log.warn("Unexpected error during payment gateway call: provider={}, operation=refund, refundId={}, exceptionType={}",
                    delegate.provider(), request.refundId(), ex.getClass().getName());
            result = new RefundResult.Indeterminate(IndeterminateReason.UNEXPECTED);
        }
        stopTimer(sample, "refund", refundOutcome(result));
        return result;
    }

    @Override
    public RefundResult queryRefund(RefundQuery query) {
        requireNoActiveTransaction("query_refund");
        Timer.Sample sample = startTimer();
        RefundResult result;
        try {
            result = delegate.queryRefund(query);
            if (result == null) {
                result = new RefundResult.Indeterminate(IndeterminateReason.INVALID_RESPONSE);
            }
        } catch (RuntimeException ex) {
            log.warn("Unexpected error during payment gateway call: provider={}, operation=query_refund, refundId={}, exceptionType={}",
                    delegate.provider(), query.refundId(), ex.getClass().getName());
            result = new RefundResult.Indeterminate(IndeterminateReason.UNEXPECTED);
        }
        stopTimer(sample, "query_refund", refundOutcome(result));
        return result;
    }

    @Override
    public SettlementPage fetchSettlementRecords(Instant from, Instant to, String cursor) {
        requireNoActiveTransaction("fetch_settlement_records");
        Timer.Sample sample = startTimer();
        try {
            SettlementPage page = delegate.fetchSettlementRecords(from, to, cursor);
            if (page == null) {
                throw new IllegalStateException("PaymentGateway.fetchSettlementRecords returned null");
            }
            stopTimer(sample, "fetch_settlement_records", "succeeded");
            return page;
        } catch (RuntimeException ex) {
            stopTimer(sample, "fetch_settlement_records", "indeterminate");
            throw ex;
        }
    }

    private static void requireNoActiveTransaction(String operation) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException(
                    "PaymentGateway." + operation + " must not be called while a database transaction is active");
        }
    }

    private Timer.Sample startTimer() {
        return meterRegistry != null ? Timer.start(meterRegistry) : null;
    }

    private void stopTimer(Timer.Sample sample, String operation, String outcome) {
        if (sample != null && meterRegistry != null) {
            sample.stop(Timer.builder(METRIC_NAME)
                    .tag("provider", delegate.provider())
                    .tag("operation", operation)
                    .tag("outcome", outcome)
                    .register(meterRegistry));
        }
    }

    private static String paymentOutcome(PaymentResult result) {
        return switch (result) {
            case PaymentResult.Succeeded _ -> "succeeded";
            case PaymentResult.Failed _ -> "failed";
            case PaymentResult.Processing _ -> "processing";
            case PaymentResult.NotFound _ -> "not_found";
            case PaymentResult.Indeterminate _ -> "indeterminate";
        };
    }

    private static String refundOutcome(RefundResult result) {
        return switch (result) {
            case RefundResult.Succeeded _ -> "succeeded";
            case RefundResult.Failed _ -> "failed";
            case RefundResult.Processing _ -> "processing";
            case RefundResult.NotFound _ -> "not_found";
            case RefundResult.Indeterminate _ -> "indeterminate";
        };
    }
}

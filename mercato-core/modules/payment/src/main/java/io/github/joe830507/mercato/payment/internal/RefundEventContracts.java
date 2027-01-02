package io.github.joe830507.mercato.payment.internal;

import io.github.joe830507.mercato.payment.internal.gateway.RefundFailureCode;
import java.time.Instant;
import java.util.Optional;

/**
 * Shared constants, reason codes, failure codes, and JSON payloads for refund commands and events
 * (docs/design/payment.md §6.1, §6.2, §12.1).
 */
final class RefundEventContracts {

    static final String SOURCE = "mercato/payment";
    static final String REQUEST_REFUND_EVENT_TYPE = "mercato.payment.request_refund";
    static final String REFUND_COMPLETED_EVENT_TYPE = "mercato.payment.refund_completed";
    static final int SCHEMA_VERSION = 1;
    static final String PAYMENT_AGGREGATE_TYPE = "payment";
    static final String REFUND_AGGREGATE_TYPE = "refund";
    static final long AGGREGATE_VERSION = 1L;

    private RefundEventContracts() {
    }

    enum RefundReasonCode {
        ORDER_CANCELLED,
        DUPLICATE_PAYMENT,
        LATE_PAYMENT,
        OUT_OF_STOCK,
        STOCK_NOT_RECOVERABLE;

        static Optional<RefundReasonCode> fromCode(String raw) {
            if (raw == null || raw.isBlank()) {
                return Optional.empty();
            }
            try {
                return Optional.of(RefundReasonCode.valueOf(raw));
            } catch (IllegalArgumentException ex) {
                return Optional.empty();
            }
        }
    }

    /**
     * Finalized set of codes stored in {@code mercato_payment.refunds.last_failure_code}
     * (docs/design/payment.md §6.2, docs/api/payment-openapi.yaml).
     */
    enum RefundLastFailureCode {
        PROVIDER_REJECTED,
        INSUFFICIENT_FUNDS,
        CARD_EXPIRED,
        INVALID_REQUEST,
        PROVIDER_INDETERMINATE,
        NOT_PROCESSED,
        PENDING_TIMEOUT,
        AMOUNT_MISMATCH;

        static RefundLastFailureCode fromGatewayCode(RefundFailureCode code) {
            return switch (code) {
                case PROVIDER_REJECTED -> PROVIDER_REJECTED;
                case INSUFFICIENT_FUNDS -> INSUFFICIENT_FUNDS;
                case CARD_EXPIRED -> CARD_EXPIRED;
                case INVALID_REQUEST -> INVALID_REQUEST;
            };
        }
    }

    /** Payload of {@code mercato.payment.request_refund} v1. */
    record RefundRequestCommand(
            String checkoutId,
            String orderId,
            String paymentId,
            Long amountMinor,
            String currency,
            String reasonCode) {
    }

    /** Payload of {@code mercato.payment.refund_completed} v1. Never includes providerTransactionId. */
    record RefundCompletedEventData(
            String refundId,
            String paymentId,
            String checkoutId,
            long amountMinor,
            String currency,
            Instant completedAt) {
    }
}

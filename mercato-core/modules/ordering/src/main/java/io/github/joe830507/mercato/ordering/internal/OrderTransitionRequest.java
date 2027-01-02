package io.github.joe830507.mercato.ordering.internal;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Input command for {@link OrderStateMachine#transition(OrderTransitionRequest)}.
 * Static factory methods enforce the required actor, fields, and invariants for each of the 11 transitions.
 */
record OrderTransitionRequest(
        String orderId,
        OrderTrigger trigger,
        OrderActorType actorType,
        String actorId,
        String reason,
        String carrier,
        String trackingNumber,
        Instant paidAt,
        String latePaymentId,
        Long latePaymentAmountMinor,
        String latePaymentCurrency,
        Duration autoCompleteAfter,
        String correlationId,
        String causationId
) {

    OrderTransitionRequest {
        requireNonBlank(orderId, "orderId");
        Objects.requireNonNull(trigger, "trigger must not be null");
        if (trigger == OrderTrigger.CHECKOUT) {
            throw new IllegalArgumentException("CHECKOUT is creation history, not a state transition");
        }
        Objects.requireNonNull(actorType, "actorType must not be null");
        if (actorType.isApiActor()) {
            requireNonBlank(actorId, "actorId");
        } else if (actorId != null) {
            throw new IllegalArgumentException("actorId must be null for " + actorType);
        }
        requireNonBlank(correlationId, "correlationId");
    }

    static OrderTransitionRequest paymentConfirmed(
            String orderId, Instant paidAt, String correlationId, String causationId
    ) {
        Objects.requireNonNull(paidAt, "paidAt must not be null");
        return new OrderTransitionRequest(
                orderId, OrderTrigger.PAYMENT_CONFIRMED, OrderActorType.PAYMENT, null,
                null, null, null, paidAt, null, null, null, null, correlationId, causationId);
    }

    static OrderTransitionRequest paymentTimeout(String orderId, String correlationId) {
        return new OrderTransitionRequest(
                orderId, OrderTrigger.PAYMENT_TIMEOUT, OrderActorType.SYSTEM, null,
                null, null, null, null, null, null, null, null, correlationId, null);
    }

    static OrderTransitionRequest latePayment(
            String orderId,
            String paymentId,
            long amountMinor,
            String currency,
            String correlationId,
            String causationId
    ) {
        requireNonBlank(paymentId, "paymentId");
        if (amountMinor <= 0) {
            throw new IllegalArgumentException("amountMinor must be positive");
        }
        requireNonBlank(currency, "currency");
        return new OrderTransitionRequest(
                orderId, OrderTrigger.LATE_PAYMENT, OrderActorType.PAYMENT, null,
                null, null, null, null, paymentId, amountMinor, currency, null, correlationId, causationId);
    }

    static OrderTransitionRequest buyerCancel(
            String orderId, String buyerId, String reason, String correlationId
    ) {
        requireNonBlank(reason, "reason");
        return new OrderTransitionRequest(
                orderId, OrderTrigger.BUYER_CANCEL, OrderActorType.BUYER, buyerId,
                reason, null, null, null, null, null, null, null, correlationId, null);
    }

    static OrderTransitionRequest paymentRecovered(
            String orderId, Instant paidAt, String correlationId, String causationId
    ) {
        Objects.requireNonNull(paidAt, "paidAt must not be null");
        return new OrderTransitionRequest(
                orderId, OrderTrigger.PAYMENT_RECOVERED, OrderActorType.PAYMENT, null,
                null, null, null, paidAt, null, null, null, null, correlationId, causationId);
    }

    static OrderTransitionRequest accept(String orderId, String staffId, String correlationId) {
        return new OrderTransitionRequest(
                orderId, OrderTrigger.ACCEPT, OrderActorType.STAFF, staffId,
                null, null, null, null, null, null, null, null, correlationId, null);
    }

    static OrderTransitionRequest staffCancel(
            String orderId, String staffId, String reason, String correlationId
    ) {
        requireNonBlank(reason, "reason");
        return new OrderTransitionRequest(
                orderId, OrderTrigger.STAFF_CANCEL, OrderActorType.STAFF, staffId,
                reason, null, null, null, null, null, null, null, correlationId, null);
    }

    static OrderTransitionRequest ship(
            String orderId, String staffId, String carrier, String trackingNumber, String correlationId
    ) {
        requireNonBlank(carrier, "carrier");
        requireNonBlank(trackingNumber, "trackingNumber");
        return new OrderTransitionRequest(
                orderId, OrderTrigger.SHIP, OrderActorType.STAFF, staffId,
                null, carrier, trackingNumber, null, null, null, null, null, correlationId, null);
    }

    static OrderTransitionRequest deliver(String orderId, String staffId, String correlationId) {
        return new OrderTransitionRequest(
                orderId, OrderTrigger.DELIVER, OrderActorType.STAFF, staffId,
                null, null, null, null, null, null, null, null, correlationId, null);
    }

    static OrderTransitionRequest confirmReceipt(String orderId, String buyerId, String correlationId) {
        return new OrderTransitionRequest(
                orderId, OrderTrigger.CONFIRM_RECEIPT, OrderActorType.BUYER, buyerId,
                null, null, null, null, null, null, null, null, correlationId, null);
    }

    static OrderTransitionRequest autoComplete(
            String orderId, Duration autoCompleteAfter, String correlationId
    ) {
        Objects.requireNonNull(autoCompleteAfter, "autoCompleteAfter must not be null");
        if (autoCompleteAfter.isNegative() || autoCompleteAfter.isZero()) {
            throw new IllegalArgumentException("autoCompleteAfter must be positive");
        }
        return new OrderTransitionRequest(
                orderId, OrderTrigger.AUTO_COMPLETE, OrderActorType.SYSTEM, null,
                null, null, null, null, null, null, null, autoCompleteAfter, correlationId, null);
    }

    static OrderTransitionRequest refundCompleted(
            String orderId, String correlationId, String causationId
    ) {
        return new OrderTransitionRequest(
                orderId, OrderTrigger.REFUND_COMPLETED, OrderActorType.PAYMENT, null,
                null, null, null, null, null, null, null, null, correlationId, causationId);
    }

    private static void requireNonBlank(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}

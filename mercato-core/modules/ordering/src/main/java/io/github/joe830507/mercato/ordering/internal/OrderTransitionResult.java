package io.github.joe830507.mercato.ordering.internal;

import java.time.Instant;
import java.util.Objects;

/**
 * Outcome of an {@link OrderStateMachine#transition(OrderTransitionRequest)} attempt.
 */
record OrderTransitionResult(
        Outcome outcome,
        String orderId,
        OrderStatus previousStatus,
        OrderStatus currentStatus,
        long version,
        Instant updatedAt
) {

    enum Outcome {
        /** Order transitioned to a new status with history and outbox commands committed. */
        TRANSITIONED,
        /** Idempotent replay of a buyer/staff operation; no history or outbox written. */
        ALREADY_IN_STATE,
        /** Disallowed transition. Rejection row written only for BUYER/STAFF actors. */
        REJECTED,
        /** Order does not exist (or is not owned by the requesting buyer). */
        NOT_FOUND,
        /** Background scan skipped the order (locked by another tx, status changed, or deadline not yet met). */
        SKIPPED
    }

    OrderTransitionResult {
        Objects.requireNonNull(outcome, "outcome must not be null");
        if (orderId == null || orderId.isBlank()) {
            throw new IllegalArgumentException("orderId must not be blank");
        }
    }

    static OrderTransitionResult transitioned(
            String orderId, OrderStatus from, OrderStatus to, long newVersion, Instant updatedAt
    ) {
        return new OrderTransitionResult(Outcome.TRANSITIONED, orderId, from, to, newVersion, updatedAt);
    }

    static OrderTransitionResult alreadyInState(
            String orderId, OrderStatus current, long version, Instant updatedAt
    ) {
        return new OrderTransitionResult(Outcome.ALREADY_IN_STATE, orderId, current, current, version, updatedAt);
    }

    static OrderTransitionResult rejected(
            String orderId, OrderStatus current, long version, Instant updatedAt
    ) {
        return new OrderTransitionResult(Outcome.REJECTED, orderId, current, current, version, updatedAt);
    }

    static OrderTransitionResult notFound(String orderId) {
        return new OrderTransitionResult(Outcome.NOT_FOUND, orderId, null, null, 0L, null);
    }

    static OrderTransitionResult skipped(String orderId, OrderStatus current) {
        return new OrderTransitionResult(Outcome.SKIPPED, orderId, current, current, 0L, null);
    }
}

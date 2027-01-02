package io.github.joe830507.mercato.ordering.internal;

import static io.github.joe830507.mercato.ordering.internal.OrderStatus.CANCELLED;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.CANCELLING;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.COMPLETED;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.DELIVERED;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.EXPIRED;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.PAID;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.PENDING_PAYMENT;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.PREPARING;
import static io.github.joe830507.mercato.ordering.internal.OrderStatus.SHIPPED;

import java.util.Objects;
import java.util.Optional;

/**
 * Authoritative transition table for orders (docs/design/ordering.md Section 3.2).
 * Only the 11 defined transition rules are permitted; every other combination is rejected.
 */
final class OrderTransitionRules {

    private OrderTransitionRules() {
    }

    /** Returns {@code true} iff {@code from -> to} appears in the Section 3.2 transition table. */
    static boolean isEdgeAllowed(OrderStatus from, OrderStatus to) {
        Objects.requireNonNull(from, "from must not be null");
        Objects.requireNonNull(to, "to must not be null");
        return switch (from) {
            case PENDING_PAYMENT -> to == PAID || to == EXPIRED || to == CANCELLED;
            case EXPIRED -> to == PAID;
            case PAID -> to == PREPARING || to == CANCELLING;
            case PREPARING -> to == SHIPPED || to == CANCELLING;
            case SHIPPED -> to == DELIVERED;
            case DELIVERED -> to == COMPLETED;
            case CANCELLING -> to == CANCELLED;
            case CANCELLED, COMPLETED -> false;
        };
    }

    /**
     * Resolves the target status for {@code (currentStatus, trigger, actorType)},
     * or empty when the combination is not an allowed state change.
     */
    static Optional<OrderStatus> targetFor(OrderStatus current, OrderTrigger trigger, OrderActorType actor) {
        Objects.requireNonNull(current, "current must not be null");
        Objects.requireNonNull(trigger, "trigger must not be null");
        Objects.requireNonNull(actor, "actor must not be null");
        return switch (trigger) {
            case CHECKOUT -> Optional.empty();
            case PAYMENT_CONFIRMED ->
                    (actor == OrderActorType.PAYMENT && current == PENDING_PAYMENT)
                            ? Optional.of(PAID) : Optional.empty();
            case PAYMENT_TIMEOUT ->
                    (actor == OrderActorType.SYSTEM && current == PENDING_PAYMENT)
                            ? Optional.of(EXPIRED) : Optional.empty();
            case LATE_PAYMENT ->
                    (actor == OrderActorType.PAYMENT && current == PENDING_PAYMENT)
                            ? Optional.of(EXPIRED) : Optional.empty();
            case BUYER_CANCEL -> {
                if (actor != OrderActorType.BUYER) {
                    yield Optional.empty();
                }
                yield switch (current) {
                    case PENDING_PAYMENT -> Optional.of(CANCELLED);
                    case PAID, PREPARING -> Optional.of(CANCELLING);
                    default -> Optional.empty();
                };
            }
            case PAYMENT_RECOVERED ->
                    (actor == OrderActorType.PAYMENT && current == EXPIRED)
                            ? Optional.of(PAID) : Optional.empty();
            case ACCEPT ->
                    (actor == OrderActorType.STAFF && current == PAID)
                            ? Optional.of(PREPARING) : Optional.empty();
            case STAFF_CANCEL ->
                    (actor == OrderActorType.STAFF && (current == PAID || current == PREPARING))
                            ? Optional.of(CANCELLING) : Optional.empty();
            case SHIP ->
                    (actor == OrderActorType.STAFF && current == PREPARING)
                            ? Optional.of(SHIPPED) : Optional.empty();
            case DELIVER ->
                    (actor == OrderActorType.STAFF && current == SHIPPED)
                            ? Optional.of(DELIVERED) : Optional.empty();
            case CONFIRM_RECEIPT ->
                    (actor == OrderActorType.BUYER && current == DELIVERED)
                            ? Optional.of(COMPLETED) : Optional.empty();
            case AUTO_COMPLETE ->
                    (actor == OrderActorType.SYSTEM && current == DELIVERED)
                            ? Optional.of(COMPLETED) : Optional.empty();
            case REFUND_COMPLETED ->
                    (actor == OrderActorType.PAYMENT && current == CANCELLING)
                            ? Optional.of(CANCELLED) : Optional.empty();
        };
    }

    /**
     * Checks whether a buyer/staff API operation is an idempotent duplicate (200 OK without history).
     * For {@link OrderTrigger#SHIP}, both carrier and trackingNumber must match the stored values.
     */
    static boolean isIdempotentReplay(
            OrderStatus current,
            OrderTrigger trigger,
            String existingCarrier,
            String existingTrackingNumber,
            String requestedCarrier,
            String requestedTrackingNumber
    ) {
        return switch (trigger) {
            case BUYER_CANCEL, STAFF_CANCEL -> current == CANCELLING || current == CANCELLED;
            case ACCEPT -> current == PREPARING;
            case SHIP -> current == SHIPPED
                    && Objects.equals(existingCarrier, requestedCarrier)
                    && Objects.equals(existingTrackingNumber, requestedTrackingNumber);
            case DELIVER -> current == DELIVERED;
            case CONFIRM_RECEIPT -> current == COMPLETED;
            default -> false;
        };
    }
}

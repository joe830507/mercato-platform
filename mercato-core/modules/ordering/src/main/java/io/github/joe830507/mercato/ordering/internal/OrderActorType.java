package io.github.joe830507.mercato.ordering.internal;

/**
 * Actor types recorded in {@code order_status_history} (docs/design/ordering.md Section 2.3 & 3.2).
 * Only {@link #BUYER} and {@link #STAFF} are recorded in {@code order_transition_rejections}.
 */
enum OrderActorType {
    BUYER,
    STAFF,
    SYSTEM,
    PAYMENT;

    boolean isApiActor() {
        return this == BUYER || this == STAFF;
    }
}

package io.github.joe830507.mercato.inventory.api;

/** Lifecycle of one checkout's reservation. {@link #CANCELLED_RESTOCKED} is absorbing. */
public enum ReservationStatus {
    /** Stock is set aside, waiting for payment. */
    HELD,
    /** Stock is sold to this checkout. */
    COMMITTED,
    /** Stock went back on sale; only a late payment may take it again. */
    RELEASED,
    /** The checkout is cancelled for good and occupies no stock. */
    CANCELLED_RESTOCKED
}

package io.github.joe830507.mercato.inventory.api;

/**
 * Result of a command on an existing reservation.
 *
 * @param status reservation status after the command; {@code null} only for {@link Outcome#NOT_FOUND}
 */
public record CommandResult(Outcome outcome, ReservationStatus status) {

    public enum Outcome {
        /** The status changed. */
        APPLIED,
        /** Duplicate or overtaken command; safe to acknowledge. */
        UNCHANGED,
        /** The command contradicts the current status and was refused; must not be ignored. */
        REJECTED,
        /** Released stock has since been sold, so it could not be taken again. */
        OUT_OF_STOCK,
        /** Returning the sold stock would take a SKU's total over the limit; nothing changed. */
        STOCK_LIMIT_EXCEEDED,
        /** This checkout never reserved anything. */
        NOT_FOUND
    }
}

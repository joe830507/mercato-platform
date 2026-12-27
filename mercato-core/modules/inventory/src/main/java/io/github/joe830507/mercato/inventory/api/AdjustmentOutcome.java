package io.github.joe830507.mercato.inventory.api;

public enum AdjustmentOutcome {
    APPLIED,
    /** The same adjustment was applied before; nothing changed. */
    ALREADY_APPLIED,
    /** It would remove more than is available; nothing changed. */
    INSUFFICIENT_STOCK,
    /** The adjustment ID was already used with different content; nothing changed. */
    ID_REUSED,
    /** The SKU belongs to another seller; nothing changed. */
    SELLER_MISMATCH
}

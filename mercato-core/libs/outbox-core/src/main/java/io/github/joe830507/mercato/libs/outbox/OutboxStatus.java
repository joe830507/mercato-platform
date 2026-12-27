package io.github.joe830507.mercato.libs.outbox;

/**
 * Lifecycle states of a row in {@code outbox_events} (per docs/mercato.md Section 8).
 */
public enum OutboxStatus {
    PENDING,
    PUBLISHED,
    FAILED
}

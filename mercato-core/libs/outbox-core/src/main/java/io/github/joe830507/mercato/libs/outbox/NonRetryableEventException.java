package io.github.joe830507.mercato.libs.outbox;

/**
 * Thrown by an {@link EventConsumer} (or {@link EventPublisher}) to signal a permanent,
 * non-retryable failure (for example, an invalid payload or terminal business rejection).
 *
 * <p>When {@link OutboxRelay} observes this exception — either directly or anywhere in the
 * {@link Throwable#getCause() cause} chain — it transitions the outbox event immediately to
 * {@link OutboxStatus#FAILED} without burning remaining automatic retries, preserving the
 * event's current {@code retry_count} (e.g., {@code 0} on the initial attempt). Any active
 * consumer transaction still rolls back (undoing partial business writes and the
 * {@link InboxGuard} marker), subsequent events on the same {@code (topic, partition_key)}
 * remain blocked in order, and operators can later recover the event via
 * {@link OutboxReplayService#replay(java.util.UUID)}.
 */
public class NonRetryableEventException extends RuntimeException {

    public NonRetryableEventException(String message) {
        super(message);
    }

    public NonRetryableEventException(String message, Throwable cause) {
        super(message, cause);
    }
}

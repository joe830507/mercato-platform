package io.github.joe830507.mercato.libs.outbox;

/**
 * Thrown by an {@link EventConsumer} (or {@link EventPublisher}) <strong>only</strong> for
 * unrecoverable event-level contract or format errors — for example, JSON deserialization
 * failure, missing required fields, or an unsupported schema version or {@code eventType}.
 *
 * <p><strong>Do NOT throw this exception for business rejections</strong> (such as an inventory
 * {@code Commit} on a {@code RELEASED} or {@code NOT_FOUND} reservation). Business rejections
 * must complete the event normally, emit an {@code ERROR} log, and increment the relevant
 * rejection metric so they never block subsequent events in the same
 * {@code (topic, partition_key)} partition.
 *
 * <p>When {@link OutboxRelay} observes this exception — either directly or anywhere in the
 * {@link Throwable#getCause() cause} chain, provided no non-{@link StackOverflowError}
 * {@link VirtualMachineError} is present in the chain — it transitions the outbox event
 * immediately to {@link OutboxStatus#FAILED} without burning remaining automatic retries,
 * preserving the event's current {@code retry_count} (e.g., {@code 0} on the initial attempt).
 * Any active consumer transaction still rolls back (undoing partial business writes and the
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

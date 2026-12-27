package io.github.joe830507.mercato.libs.outbox;

import java.util.UUID;

/**
 * Thrown when an operation references an outbox event ID that does not exist.
 */
public class OutboxEventNotFoundException extends RuntimeException {

    private final UUID eventId;

    public OutboxEventNotFoundException(UUID eventId) {
        super("Outbox event not found: " + eventId);
        this.eventId = eventId;
    }

    public UUID getEventId() {
        return eventId;
    }
}

package io.github.joe830507.mercato.libs.outbox;

import java.util.UUID;

/**
 * Thrown when a manual replay is requested for an outbox event whose status is not {@link OutboxStatus#FAILED}.
 */
public class OutboxReplayNotAllowedException extends RuntimeException {

    private final UUID eventId;
    private final OutboxStatus currentStatus;

    public OutboxReplayNotAllowedException(UUID eventId, OutboxStatus currentStatus) {
        super("Cannot replay outbox event " + eventId + " with status " + currentStatus
                + "; only FAILED events may be replayed");
        this.eventId = eventId;
        this.currentStatus = currentStatus;
    }

    public UUID getEventId() {
        return eventId;
    }

    public OutboxStatus getCurrentStatus() {
        return currentStatus;
    }
}

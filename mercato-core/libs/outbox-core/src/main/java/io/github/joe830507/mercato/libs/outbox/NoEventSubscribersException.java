package io.github.joe830507.mercato.libs.outbox;

/**
 * Thrown by {@link InProcessEventPublisher} when no consumer is registered for an event's topic,
 * preventing events from being silently marked {@code PUBLISHED} without delivery.
 */
public class NoEventSubscribersException extends RuntimeException {

    private final String topic;

    public NoEventSubscribersException(String topic) {
        super("No subscribers registered for topic: " + topic);
        this.topic = topic;
    }

    public String getTopic() {
        return topic;
    }
}

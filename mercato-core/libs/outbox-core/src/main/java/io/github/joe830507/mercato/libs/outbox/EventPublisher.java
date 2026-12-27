package io.github.joe830507.mercato.libs.outbox;

/**
 * Transport abstraction for delivering outbox events.
 * P0a uses {@link InProcessEventPublisher}; P2 swaps in a Kafka/Redpanda adapter without
 * changing callers, {@link OutboxWriter}, or {@link OutboxRelay}.
 */
@FunctionalInterface
public interface EventPublisher {

    void publish(OutboxEvent event);
}

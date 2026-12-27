package io.github.joe830507.mercato.libs.outbox;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * P0a in-process {@link EventPublisher} adapter.
 * Routes published {@link OutboxEvent}s to subscribers registered for the event's topic
 * (plus any wildcard subscribers). Consumers are expected to run their own transaction +
 * {@link InboxGuard} so duplicate deliveries are idempotent.
 */
public class InProcessEventPublisher implements EventPublisher {

    private final Map<String, List<EventConsumer>> topicConsumers = new ConcurrentHashMap<>();
    private final List<EventConsumer> allTopicConsumers = new CopyOnWriteArrayList<>();

    public void subscribe(String topic, EventConsumer consumer) {
        Objects.requireNonNull(topic, "topic must not be null");
        Objects.requireNonNull(consumer, "consumer must not be null");
        topicConsumers.computeIfAbsent(topic, ignored -> new CopyOnWriteArrayList<>()).add(consumer);
    }

    public void subscribeAll(EventConsumer consumer) {
        Objects.requireNonNull(consumer, "consumer must not be null");
        allTopicConsumers.add(consumer);
    }

    @Override
    public void publish(OutboxEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        List<EventConsumer> subscribers = topicConsumers.getOrDefault(event.topic(), List.of());
        for (EventConsumer consumer : subscribers) {
            consumer.accept(event);
        }
        for (EventConsumer consumer : allTopicConsumers) {
            consumer.accept(event);
        }
    }
}

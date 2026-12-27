package io.github.joe830507.mercato.libs.outbox;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * P0a in-process {@link EventPublisher} adapter.
 * Routes published {@link OutboxEvent}s to subscribers registered for the event's topic
 * (plus any wildcard subscribers).
 *
 * <p>Each {@link EventConsumer#accept(OutboxEvent)} invocation is wrapped in its own
 * {@link TransactionDefinition#PROPAGATION_REQUIRES_NEW} transaction, matching P2 Kafka
 * independent consumer transactions and preventing synchronous {@code Propagation.REQUIRED}
 * consumers from marking the caller's {@link OutboxRelay} transaction {@code rollback-only}
 * when a consumer fails.
 *
 * <p>Operational notes:
 * <ul>
 *   <li>If multiple consumers subscribe to the same topic and consumer B fails after consumer A
 *       has already committed, {@link OutboxRelay} retries the event and redelivers to both;
 *       consumer A's {@link InboxGuard} ensures its side effect is applied at most once.</li>
 *   <li>While invoking a consumer, a single relay thread temporarily holds 2 JDBC connections
 *       ({@code REQUIRES_NEW} inside {@code REQUIRES_NEW}). Configure HikariCP
 *       {@code maximum-pool-size} strictly greater than {@code 2 * relayConcurrency + webConcurrency}.</li>
 * </ul>
 */
public class InProcessEventPublisher implements EventPublisher {

    private final TransactionTemplate consumerRequiresNewTx;
    private final Map<String, List<EventConsumer>> topicConsumers = new ConcurrentHashMap<>();
    private final List<EventConsumer> allTopicConsumers = new CopyOnWriteArrayList<>();

    public InProcessEventPublisher(PlatformTransactionManager transactionManager) {
        Objects.requireNonNull(transactionManager, "transactionManager must not be null");
        this.consumerRequiresNewTx = new TransactionTemplate(transactionManager);
        this.consumerRequiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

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
            consumerRequiresNewTx.executeWithoutResult(status -> consumer.accept(event));
        }
        for (EventConsumer consumer : allTopicConsumers) {
            consumerRequiresNewTx.executeWithoutResult(status -> consumer.accept(event));
        }
    }
}

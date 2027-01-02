package io.github.joe830507.mercato.libs.outbox;

import io.opentelemetry.api.OpenTelemetry;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.springframework.jdbc.core.JdbcOperations;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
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
 * <p>After each consumer returns normally, a lightweight {@code SELECT 1} probe runs on the same
 * transaction connection so that if a consumer caught and swallowed a PostgreSQL SQL error
 * (leaving the transaction in {@code 25P02} aborted state), the failure is detected immediately
 * instead of silently committing an aborted transaction and falsely marking the event
 * {@code PUBLISHED}.
 *
 * <p>If no consumer is registered for the event's topic (and no wildcard subscriber is registered),
 * {@link #publish(OutboxEvent)} throws {@link NoEventSubscribersException} so {@link OutboxRelay}
 * retries and alerts via {@code FAILED} rather than silently dropping the event.
 *
 * <p>Operational notes:
 * <ul>
 *   <li>If multiple consumers subscribe to the same topic and consumer B fails after consumer A
 *       has already committed, {@link OutboxRelay} retries the event and redelivers to both;
 *       consumer A's {@link InboxGuard} ensures its side effect is applied at most once.</li>
 *   <li>Because {@link OutboxRelay} commits its lease-claim transaction (Tx1a) before calling
 *       {@link #publish(OutboxEvent)}, each relay thread holds at most 1 JDBC connection during
 *       consumer execution.</li>
 * </ul>
 */
public class InProcessEventPublisher implements EventPublisher {

    private final TransactionTemplate consumerRequiresNewTx;
    private final JdbcOperations jdbcOperations;
    private final ConsumerTracing tracing;
    private final Map<String, List<EventConsumer>> topicConsumers = new ConcurrentHashMap<>();
    private final List<EventConsumer> allTopicConsumers = new CopyOnWriteArrayList<>();

    public InProcessEventPublisher(
            PlatformTransactionManager transactionManager,
            NamedParameterJdbcTemplate namedJdbcTemplate
    ) {
        this(
                transactionManager,
                Objects.requireNonNull(namedJdbcTemplate, "namedJdbcTemplate must not be null").getJdbcOperations()
        );
    }

    public InProcessEventPublisher(
            PlatformTransactionManager transactionManager,
            JdbcOperations jdbcOperations
    ) {
        this(transactionManager, jdbcOperations, OpenTelemetry.noop());
    }

    InProcessEventPublisher(
            PlatformTransactionManager transactionManager,
            JdbcOperations jdbcOperations,
            OpenTelemetry telemetry
    ) {
        this.tracing = new ConsumerTracing(telemetry);
        Objects.requireNonNull(transactionManager, "transactionManager must not be null");
        this.jdbcOperations = Objects.requireNonNull(jdbcOperations, "jdbcOperations must not be null");
        this.consumerRequiresNewTx = new TransactionTemplate(transactionManager);
        this.consumerRequiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void subscribe(String topic, EventConsumer consumer) {
        Objects.requireNonNull(topic, "topic must not be null");
        Objects.requireNonNull(consumer, "consumer must not be null");
        topicConsumers.computeIfAbsent(topic, ignored -> new CopyOnWriteArrayList<>()).add(consumer);
    }

    /** The topics that have a consumer of their own. */
    public Set<String> subscribedTopics() {
        return Set.copyOf(topicConsumers.keySet());
    }

    public void subscribeAll(EventConsumer consumer) {
        Objects.requireNonNull(consumer, "consumer must not be null");
        allTopicConsumers.add(consumer);
    }

    @Override
    public void publish(OutboxEvent event) {
        Objects.requireNonNull(event, "event must not be null");
        List<EventConsumer> subscribers = topicConsumers.getOrDefault(event.topic(), List.of());
        if (subscribers.isEmpty() && allTopicConsumers.isEmpty()) {
            throw new NoEventSubscribersException(event.topic());
        }
        for (EventConsumer consumer : subscribers) {
            invokeInIsolatedTransaction(consumer, event);
        }
        for (EventConsumer consumer : allTopicConsumers) {
            invokeInIsolatedTransaction(consumer, event);
        }
    }

    private void invokeInIsolatedTransaction(EventConsumer consumer, OutboxEvent event) {
        tracing.consume(event, () -> consumerRequiresNewTx.executeWithoutResult(status -> {
            consumer.accept(event);
            // Detect PostgreSQL 25P02 aborted transaction if consumer swallowed a SQL exception.
            jdbcOperations.queryForObject("SELECT 1", Integer.class);
        }));
    }
}

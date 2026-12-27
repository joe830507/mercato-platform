package io.github.joe830507.mercato.libs.outbox;

import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Idempotent Inbox guard backed by {@code processed_events} (per docs/mercato.md Section 8).
 * Inserts {@code (consumer_group, event_id)} inside the caller's active PostgreSQL transaction
 * using {@code ON CONFLICT DO NOTHING} so business side effects execute at most once and roll
 * back atomically with the inbox marker if the consumer fails before commit.
 */
public class InboxGuard {

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final Clock clock;
    private final String insertSql;

    public InboxGuard(
            NamedParameterJdbcTemplate jdbcTemplate,
            Clock clock,
            OutboxProperties properties
    ) {
        this.jdbcTemplate = Objects.requireNonNull(jdbcTemplate, "jdbcTemplate must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        Objects.requireNonNull(properties, "properties must not be null");

        String table = properties.getSchema() + ".processed_events";
        this.insertSql = """
                INSERT INTO %s (consumer_group, event_id, event_type, processed_at)
                VALUES (:consumerGroup, :eventId, :eventType, :processedAt)
                ON CONFLICT (consumer_group, event_id) DO NOTHING
                """.formatted(table);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean executeOnce(String consumerGroup, OutboxEvent event, Runnable action) {
        Objects.requireNonNull(event, "event must not be null");
        return executeOnce(consumerGroup, event.eventId(), event.eventType(), action);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean executeOnce(String consumerGroup, EventEnvelope<?> envelope, Runnable action) {
        Objects.requireNonNull(envelope, "envelope must not be null");
        return executeOnce(consumerGroup, envelope.eventId(), envelope.eventType(), action);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean executeOnce(String consumerGroup, UUID eventId, String eventType, Runnable action) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalTransactionStateException(
                    "InboxGuard.executeOnce must be invoked within an active database transaction"
            );
        }
        if (consumerGroup == null || consumerGroup.isBlank()) {
            throw new IllegalArgumentException("consumerGroup must not be null or blank");
        }
        Objects.requireNonNull(eventId, "eventId must not be null");
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("eventType must not be null or blank");
        }
        Objects.requireNonNull(action, "action must not be null");

        Instant now = clock.instant();
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("consumerGroup", consumerGroup)
                .addValue("eventId", eventId)
                .addValue("eventType", eventType)
                .addValue("processedAt", OffsetDateTime.ofInstant(now, ZoneOffset.UTC));

        int inserted = jdbcTemplate.update(insertSql, params);
        if (inserted == 0) {
            return false;
        }

        action.run();
        return true;
    }
}

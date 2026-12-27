package io.github.joe830507.mercato.libs.outbox;

import java.time.Instant;
import java.util.UUID;

/**
 * Persisted transactional outbox event record.
 */
public record OutboxEvent(
        long sequenceId,
        UUID eventId,
        String aggregateType,
        String aggregateId,
        String partitionKey,
        long aggregateVersion,
        String eventType,
        int schemaVersion,
        String topic,
        String idempotencyKey,
        String correlationId,
        String causationId,
        String traceparent,
        String payload,
        OutboxStatus status,
        int retryCount,
        Instant nextRetryAt,
        String lastError,
        Instant occurredAt,
        Instant publishedAt,
        Instant createdAt
) {
}

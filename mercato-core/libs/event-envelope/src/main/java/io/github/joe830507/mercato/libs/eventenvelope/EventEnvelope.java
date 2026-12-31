package io.github.joe830507.mercato.libs.eventenvelope;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * Language-agnostic CloudEvents 1.0 inspired event envelope (per docs/mercato.md Section 7).
 *
 * @param <T> domain event payload type
 */
public record EventEnvelope<T>(
        String specversion,
        UUID eventId,
        String eventType,
        int schemaVersion,
        String source,
        Instant occurredAt,
        String aggregateType,
        String aggregateId,
        long aggregateVersion,
        String partitionKey,
        String checkoutId,
        String sellerId,
        String idempotencyKey,
        String correlationId,
        String causationId,
        String traceparent,
        String datacontenttype,
        T data
) {

    public static final String SPEC_VERSION_1_0 = "1.0";
    public static final String CONTENT_TYPE_JSON = "application/json";

    public EventEnvelope {
        requireNonBlank(specversion, "specversion");
        Objects.requireNonNull(eventId, "eventId must not be null");
        requireNonBlank(eventType, "eventType");
        if (schemaVersion < 1) {
            throw new IllegalArgumentException("schemaVersion must be >= 1, got: " + schemaVersion);
        }
        requireNonBlank(source, "source");
        Objects.requireNonNull(occurredAt, "occurredAt must not be null");
        requireNonBlank(aggregateType, "aggregateType");
        requireNonBlank(aggregateId, "aggregateId");
        if (aggregateVersion < 1) {
            throw new IllegalArgumentException("aggregateVersion must be >= 1, got: " + aggregateVersion);
        }
        requireNonBlank(partitionKey, "partitionKey");
        requireNonBlank(idempotencyKey, "idempotencyKey");
        requireNonBlank(correlationId, "correlationId");
        requireNonBlank(datacontenttype, "datacontenttype");
        Objects.requireNonNull(data, "data must not be null");
    }

    /** This envelope with another {@code traceparent}. */
    public EventEnvelope<T> withTraceparent(String traceparent) {
        return new EventEnvelope<>(specversion, eventId, eventType, schemaVersion, source, occurredAt,
                aggregateType, aggregateId, aggregateVersion, partitionKey, checkoutId, sellerId,
                idempotencyKey, correlationId, causationId, traceparent, datacontenttype, data);
    }

    public static <T> Builder<T> builder() {
        return new Builder<>();
    }

    private static void requireNonBlank(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be null or blank");
        }
    }

    public static final class Builder<T> {
        private String specversion = SPEC_VERSION_1_0;
        private UUID eventId;
        private String eventType;
        private int schemaVersion = 1;
        private String source;
        private Instant occurredAt;
        private String aggregateType;
        private String aggregateId;
        private long aggregateVersion = 1L;
        private String partitionKey;
        private String checkoutId;
        private String sellerId;
        private String idempotencyKey;
        private String correlationId;
        private String causationId;
        private String traceparent;
        private String datacontenttype = CONTENT_TYPE_JSON;
        private T data;

        private Builder() {
        }

        public Builder<T> specversion(String specversion) {
            this.specversion = specversion;
            return this;
        }

        public Builder<T> eventId(UUID eventId) {
            this.eventId = eventId;
            return this;
        }

        public Builder<T> eventType(String eventType) {
            this.eventType = eventType;
            return this;
        }

        public Builder<T> schemaVersion(int schemaVersion) {
            this.schemaVersion = schemaVersion;
            return this;
        }

        public Builder<T> source(String source) {
            this.source = source;
            return this;
        }

        public Builder<T> occurredAt(Instant occurredAt) {
            this.occurredAt = occurredAt;
            return this;
        }

        public Builder<T> aggregateType(String aggregateType) {
            this.aggregateType = aggregateType;
            return this;
        }

        public Builder<T> aggregateId(String aggregateId) {
            this.aggregateId = aggregateId;
            return this;
        }

        public Builder<T> aggregateVersion(long aggregateVersion) {
            this.aggregateVersion = aggregateVersion;
            return this;
        }

        public Builder<T> partitionKey(String partitionKey) {
            this.partitionKey = partitionKey;
            return this;
        }

        public Builder<T> checkoutId(String checkoutId) {
            this.checkoutId = checkoutId;
            return this;
        }

        public Builder<T> sellerId(String sellerId) {
            this.sellerId = sellerId;
            return this;
        }

        public Builder<T> idempotencyKey(String idempotencyKey) {
            this.idempotencyKey = idempotencyKey;
            return this;
        }

        public Builder<T> correlationId(String correlationId) {
            this.correlationId = correlationId;
            return this;
        }

        public Builder<T> causationId(String causationId) {
            this.causationId = causationId;
            return this;
        }

        public Builder<T> traceparent(String traceparent) {
            this.traceparent = traceparent;
            return this;
        }

        public Builder<T> datacontenttype(String datacontenttype) {
            this.datacontenttype = datacontenttype;
            return this;
        }

        public Builder<T> data(T data) {
            this.data = data;
            return this;
        }

        public EventEnvelope<T> build() {
            String resolvedPartitionKey = this.partitionKey;
            if (resolvedPartitionKey == null || resolvedPartitionKey.isBlank()) {
                resolvedPartitionKey = (this.checkoutId != null && !this.checkoutId.isBlank())
                        ? this.checkoutId
                        : this.aggregateId;
            }
            return new EventEnvelope<>(
                    specversion,
                    eventId,
                    eventType,
                    schemaVersion,
                    source,
                    occurredAt,
                    aggregateType,
                    aggregateId,
                    aggregateVersion,
                    resolvedPartitionKey,
                    checkoutId,
                    sellerId,
                    idempotencyKey,
                    correlationId,
                    causationId,
                    traceparent,
                    datacontenttype,
                    data
            );
        }
    }
}

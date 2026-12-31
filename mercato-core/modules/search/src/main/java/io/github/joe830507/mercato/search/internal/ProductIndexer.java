package io.github.joe830507.mercato.search.internal;

import io.github.joe830507.mercato.catalog.api.CatalogEvents;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.outbox.EventConsumer;
import io.github.joe830507.mercato.libs.outbox.InProcessEventPublisher;
import io.github.joe830507.mercato.libs.outbox.InboxGuard;
import io.github.joe830507.mercato.libs.outbox.NonRetryableEventException;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Keeps the index in step with catalog events. The Inbox drops repeated events; the version check in
 * {@link ProductIndexRepository#upsertIfNewer} drops outdated ones.
 */
@Component
class ProductIndexer implements EventConsumer {

    static final String CONSUMER_GROUP = "search.product-index";

    private static final TypeReference<EventEnvelope<ProductSnapshot>> PRODUCT_ENVELOPE =
            new TypeReference<>() { };

    private final ProductIndexRepository repository;
    private final InboxGuard inbox;
    private final ObjectMapper objectMapper;
    private final IndexDelayMetrics delay;

    ProductIndexer(
            ProductIndexRepository repository,
            InboxGuard inbox,
            ObjectMapper objectMapper,
            InProcessEventPublisher events,
            IndexDelayMetrics delay) {
        this.delay = delay;
        this.repository = repository;
        this.inbox = inbox;
        this.objectMapper = objectMapper;
        events.subscribe(EventTopics.CATALOG_EVENTS_V1, this);
    }

    @Override
    public void accept(OutboxEvent event) {
        if (!CatalogEvents.PRODUCT_CHANGED.equals(event.eventType())) {
            return; // other catalog events are none of this module's business
        }
        inbox.executeOnce(CONSUMER_GROUP, event, () -> {
            if (repository.upsertIfNewer(readProduct(event))) {
                delay.recordOnCommit(event.occurredAt());
            }
        });
    }

    /**
     * Only reading the event can fail for good. Anything that goes wrong while writing the index is left
     * as it is, so the relay retries it.
     */
    private ProductSnapshot readProduct(OutboxEvent event) {
        if (event.schemaVersion() != CatalogEvents.PRODUCT_CHANGED_SCHEMA_VERSION) {
            throw unprocessable(event, "unsupported schema version " + event.schemaVersion(), null);
        }
        EventEnvelope<ProductSnapshot> envelope;
        try {
            envelope = objectMapper.readValue(event.payload(), PRODUCT_ENVELOPE);
        } catch (JacksonException ex) {
            throw unprocessable(event, "malformed payload", ex);
        }
        if (envelope == null) {
            throw unprocessable(event, "malformed payload: JSON null", null);
        }
        ProductSnapshot product = envelope.data();
        if (!product.productId().equals(event.partitionKey()) || product.version() != event.aggregateVersion()) {
            throw unprocessable(event, "payload is for product " + product.productId()
                    + " version " + product.version(), null);
        }
        return product;
    }

    /** The event itself is invalid: the relay moves it straight to FAILED and raises the alert. */
    private static NonRetryableEventException unprocessable(OutboxEvent event, String reason, Throwable cause) {
        return new NonRetryableEventException("Cannot index product " + event.partitionKey()
                + " version " + event.aggregateVersion() + ": " + reason, cause);
    }
}

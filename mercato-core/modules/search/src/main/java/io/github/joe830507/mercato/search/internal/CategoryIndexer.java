package io.github.joe830507.mercato.search.internal;

import io.github.joe830507.mercato.catalog.api.CatalogEvents;
import io.github.joe830507.mercato.catalog.api.CategorySnapshot;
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
 * Keeps the category names in step with catalog events. The Inbox drops repeated events; the version check
 * and the tombstone in {@link CategoryIndexRepository#upsertIfNewer} drop outdated ones.
 */
@Component
class CategoryIndexer implements EventConsumer {

    static final String CONSUMER_GROUP = "search.category-index";

    private static final TypeReference<EventEnvelope<CategorySnapshot>> CATEGORY_ENVELOPE =
            new TypeReference<>() { };

    private final CategoryIndexRepository repository;
    private final InboxGuard inbox;
    private final ObjectMapper objectMapper;
    private final IndexDelayMetrics delay;

    CategoryIndexer(
            CategoryIndexRepository repository,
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
        if (!CatalogEvents.CATEGORY_CHANGED.equals(event.eventType())) {
            return;
        }
        inbox.executeOnce(CONSUMER_GROUP, event, () -> {
            CategorySnapshot category = readCategory(event);
            if (repository.upsertIfNewer(
                    category.categoryId(), category.version(), category.name(), category.deleted())) {
                delay.recordOnCommit(event.occurredAt());
            }
        });
    }

    /** As for products: only an unreadable event fails for good, anything else is retried. */
    private CategorySnapshot readCategory(OutboxEvent event) {
        if (event.schemaVersion() != CatalogEvents.CATEGORY_CHANGED_SCHEMA_VERSION) {
            throw unprocessable(event, "unsupported schema version " + event.schemaVersion(), null);
        }
        EventEnvelope<CategorySnapshot> envelope;
        try {
            envelope = objectMapper.readValue(event.payload(), CATEGORY_ENVELOPE);
        } catch (JacksonException ex) {
            throw unprocessable(event, "malformed payload", ex);
        }
        if (envelope == null) {
            throw unprocessable(event, "malformed payload: JSON null", null);
        }
        CategorySnapshot category = envelope.data();
        if (!category.categoryId().equals(event.partitionKey()) || category.version() != event.aggregateVersion()) {
            throw unprocessable(event, "payload is for category " + category.categoryId()
                    + " version " + category.version(), null);
        }
        return category;
    }

    private static NonRetryableEventException unprocessable(OutboxEvent event, String reason, Throwable cause) {
        return new NonRetryableEventException("Cannot index category " + event.partitionKey()
                + " version " + event.aggregateVersion() + ": " + reason, cause);
    }
}

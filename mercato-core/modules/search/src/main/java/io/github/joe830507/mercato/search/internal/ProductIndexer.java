package io.github.joe830507.mercato.search.internal;

import io.github.joe830507.mercato.catalog.api.CatalogEvents;
import io.github.joe830507.mercato.catalog.api.ProductSnapshot;
import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import io.github.joe830507.mercato.libs.outbox.EventConsumer;
import io.github.joe830507.mercato.libs.outbox.InProcessEventPublisher;
import io.github.joe830507.mercato.libs.outbox.InboxGuard;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

/**
 * Keeps the index in step with catalog events. The Inbox drops repeated events; the version check in
 * {@link ProductIndexRepository#upsertIfNewer} drops outdated ones.
 */
@Component
class ProductIndexer implements EventConsumer {

    static final String CONSUMER_GROUP = "search.product-index";

    private final ProductIndexRepository repository;
    private final InboxGuard inbox;
    private final ObjectMapper objectMapper;

    ProductIndexer(
            ProductIndexRepository repository,
            InboxGuard inbox,
            ObjectMapper objectMapper,
            InProcessEventPublisher events) {
        this.repository = repository;
        this.inbox = inbox;
        this.objectMapper = objectMapper;
        events.subscribe(EventTopics.CATALOG_EVENTS_V1, this);
    }

    @Override
    public void accept(OutboxEvent event) {
        if (!CatalogEvents.PRODUCT_CHANGED.equals(event.eventType())) {
            return;
        }
        if (event.schemaVersion() != CatalogEvents.PRODUCT_CHANGED_SCHEMA_VERSION) {
            throw new IllegalArgumentException("Unsupported schemaVersion " + event.schemaVersion()
                    + " of " + event.eventType() + " event " + event.eventId());
        }
        inbox.executeOnce(CONSUMER_GROUP, event, () -> {
            ProductSnapshot product = objectMapper.treeToValue(
                    objectMapper.readTree(event.payload()).get("data"), ProductSnapshot.class);
            repository.upsertIfNewer(product);
        });
    }
}

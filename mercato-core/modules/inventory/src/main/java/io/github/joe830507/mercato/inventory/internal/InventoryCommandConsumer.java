package io.github.joe830507.mercato.inventory.internal;

import io.github.joe830507.mercato.inventory.api.CommandResult;
import io.github.joe830507.mercato.inventory.api.InventoryCommand;
import io.github.joe830507.mercato.inventory.api.InventoryCommandType;
import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.outbox.EventConsumer;
import io.github.joe830507.mercato.libs.outbox.InProcessEventPublisher;
import io.github.joe830507.mercato.libs.outbox.InboxGuard;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import jakarta.annotation.PostConstruct;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Applies inventory commands delivered as events. The publisher opens one transaction per event;
 * the Inbox record and the stock change both join it, so any exception undoes both and the relay
 * delivers the event again.
 */
@Component
class InventoryCommandConsumer implements EventConsumer {

    static final String CONSUMER_GROUP = "inventory";

    private static final TypeReference<EventEnvelope<InventoryCommand>> COMMAND_ENVELOPE =
            new TypeReference<>() { };

    private final InProcessEventPublisher publisher;
    private final InboxGuard inbox;
    private final InventoryModuleApi inventory;
    private final ObjectMapper objectMapper;

    InventoryCommandConsumer(
            InProcessEventPublisher publisher,
            InboxGuard inbox,
            InventoryModuleApi inventory,
            ObjectMapper objectMapper
    ) {
        this.publisher = publisher;
        this.inbox = inbox;
        this.inventory = inventory;
        this.objectMapper = objectMapper;
    }

    /** Runs while the context is starting; the relay only polls once the application is ready. */
    @PostConstruct
    void subscribe() {
        publisher.subscribe(InventoryCommandType.TOPIC, this);
    }

    @Override
    public void accept(OutboxEvent event) {
        if (!event.eventType().startsWith(InventoryCommandType.EVENT_TYPE_PREFIX)) {
            return; // An order event for other consumers of the shared topic.
        }
        inbox.executeOnce(CONSUMER_GROUP, event, () -> handle(event));
    }

    private void handle(OutboxEvent event) {
        InventoryCommandType type = InventoryCommandType.fromEventType(event.eventType())
                .orElseThrow(() -> unprocessable(event, "unknown command type", null));
        if (event.schemaVersion() != InventoryCommandType.SCHEMA_VERSION) {
            throw unprocessable(event, "unsupported schema version " + event.schemaVersion(), null);
        }
        String checkoutId = readCheckoutId(event);

        CommandResult result = switch (type) {
            case COMMIT -> inventory.commit(checkoutId);
            case RELEASE -> inventory.release(checkoutId);
            case CANCEL_RESTOCK -> inventory.cancelRestock(checkoutId);
        };
        switch (result.outcome()) {
            case APPLIED, UNCHANGED -> { }
            case REJECTED, NOT_FOUND, OUT_OF_STOCK -> throw unprocessable(
                    event, result.outcome() + ", reservation status " + result.status(), null);
        }
    }

    private String readCheckoutId(OutboxEvent event) {
        String checkoutId;
        try {
            checkoutId = objectMapper.readValue(event.payload(), COMMAND_ENVELOPE).data().checkoutId();
        } catch (JacksonException ex) {
            throw unprocessable(event, "malformed payload", ex);
        }
        if (!checkoutId.equals(event.partitionKey())) {
            throw unprocessable(event, "partition key " + event.partitionKey() + " is not the checkout ID", null);
        }
        return checkoutId;
    }

    /** Retrying cannot help these events. */
    private static RuntimeException unprocessable(OutboxEvent event, String reason, Throwable cause) {
        return new IllegalStateException(
                "Cannot process " + event.eventType() + " for checkout " + event.partitionKey() + ": " + reason,
                cause);
    }
}

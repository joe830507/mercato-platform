package io.github.joe830507.mercato.inventory.internal;

import io.github.joe830507.mercato.inventory.api.CommandResult;
import io.github.joe830507.mercato.inventory.api.InventoryCommand;
import io.github.joe830507.mercato.inventory.api.InventoryCommandType;
import io.github.joe830507.mercato.inventory.api.InventoryModuleApi;
import io.github.joe830507.mercato.libs.eventenvelope.EventEnvelope;
import io.github.joe830507.mercato.libs.observability.CorrelationId;
import io.github.joe830507.mercato.libs.outbox.EventConsumer;
import io.github.joe830507.mercato.libs.outbox.InProcessEventPublisher;
import io.github.joe830507.mercato.libs.outbox.InboxGuard;
import io.github.joe830507.mercato.libs.outbox.NonRetryableEventException;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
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

    private static final Logger log = LoggerFactory.getLogger(InventoryCommandConsumer.class);

    private static final TypeReference<EventEnvelope<InventoryCommand>> COMMAND_ENVELOPE =
            new TypeReference<>() { };

    private final InProcessEventPublisher publisher;
    private final InboxGuard inbox;
    private final InventoryModuleApi inventory;
    private final ObjectMapper objectMapper;
    private final InventoryMetrics metrics;

    InventoryCommandConsumer(
            InProcessEventPublisher publisher,
            InboxGuard inbox,
            InventoryModuleApi inventory,
            ObjectMapper objectMapper,
            InventoryMetrics metrics
    ) {
        this.publisher = publisher;
        this.inbox = inbox;
        this.inventory = inventory;
        this.objectMapper = objectMapper;
        this.metrics = metrics;
    }

    /** Runs while the context is starting; the relay only polls once the application is ready. */
    @PostConstruct
    void subscribe() {
        publisher.subscribe(InventoryCommandType.TOPIC, this);
    }

    @Override
    public void accept(OutboxEvent event) {
        // The ledger and the logs carry the ID of the request that caused the command.
        try (MDC.MDCCloseable ignored = MDC.putCloseable(CorrelationId.MDC_KEY, event.correlationId())) {
            inbox.executeOnce(CONSUMER_GROUP, event, () -> handle(event));
        }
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
            case REJECTED, NOT_FOUND, OUT_OF_STOCK -> reportRejection(event, checkoutId, result);
            // Someone has to make room first, then replay the event.
            case STOCK_LIMIT_EXCEEDED -> throw unprocessable(event, "restocking would exceed the stock limit", null);
        }
    }

    /**
     * Orders and inventory disagree and redelivery cannot fix that, so the event counts as processed
     * and later commands of the checkout still run. Logged before the commit: a crash in between
     * repeats the log instead of losing it. The counter only counts committed events.
     */
    private void reportRejection(OutboxEvent event, String checkoutId, CommandResult result) {
        metrics.commandRejected(result.outcome() == CommandResult.Outcome.NOT_FOUND);
        log.error("Inventory command rejected: event_id={}, event_type={}, checkout_id={}, outcome={}, status={}",
                event.eventId(), event.eventType(), checkoutId, result.outcome(), result.status());
    }

    private String readCheckoutId(OutboxEvent event) {
        EventEnvelope<InventoryCommand> envelope;
        try {
            envelope = objectMapper.readValue(event.payload(), COMMAND_ENVELOPE);
        } catch (JacksonException ex) {
            throw unprocessable(event, "malformed payload", ex);
        }
        if (envelope == null) {
            throw unprocessable(event, "malformed payload: JSON null", null);
        }
        String checkoutId = envelope.data().checkoutId();
        if (!checkoutId.equals(event.partitionKey())) {
            throw unprocessable(event, "partition key " + event.partitionKey() + " is not the checkout ID", null);
        }
        return checkoutId;
    }

    /** The event itself is invalid: the relay moves it straight to FAILED and raises the alert. */
    private static NonRetryableEventException unprocessable(OutboxEvent event, String reason, Throwable cause) {
        return new NonRetryableEventException(
                "Cannot process " + event.eventType() + " for checkout " + event.partitionKey() + ": " + reason,
                cause);
    }
}

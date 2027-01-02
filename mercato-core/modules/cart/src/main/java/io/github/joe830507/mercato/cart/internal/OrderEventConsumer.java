package io.github.joe830507.mercato.cart.internal;

import io.github.joe830507.mercato.cart.internal.CartMetrics.DeductionFailure;
import io.github.joe830507.mercato.cart.internal.CartMetrics.Operation;
import io.github.joe830507.mercato.libs.observability.CorrelationId;
import io.github.joe830507.mercato.libs.outbox.EventConsumer;
import io.github.joe830507.mercato.libs.outbox.InProcessEventPublisher;
import io.github.joe830507.mercato.libs.outbox.InboxGuard;
import io.github.joe830507.mercato.libs.outbox.NonRetryableEventException;
import io.github.joe830507.mercato.libs.outbox.OutboxEvent;
import jakarta.annotation.PostConstruct;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Deducts what a new order bought from the buyer's cart (docs/design/cart.md, section 4.5). The publisher opens
 * one transaction per event; the Inbox record and the cart change both join it, so any exception undoes both.
 * Other order events are ignored: a cancelled or expired order puts nothing back.
 */
@Component
class OrderEventConsumer implements EventConsumer {

    static final String CONSUMER_GROUP = "cart";
    private static final int MAX_CUSTOMER_ID = 128;

    private final InProcessEventPublisher publisher;
    private final InboxGuard inbox;
    private final CartRepository repository;
    private final CartService cart;
    private final CartMetrics metrics;
    private final ObjectMapper objectMapper;

    OrderEventConsumer(InProcessEventPublisher publisher, InboxGuard inbox, CartRepository repository,
            CartService cart, CartMetrics metrics, ObjectMapper objectMapper) {
        this.publisher = publisher;
        this.inbox = inbox;
        this.repository = repository;
        this.cart = cart;
        this.metrics = metrics;
        this.objectMapper = objectMapper;
    }

    /** Runs while the context is starting; the relay only polls once the application is ready. */
    @PostConstruct
    void subscribe() {
        publisher.subscribe(OrderCreated.TOPIC, this);
    }

    @Override
    public void accept(OutboxEvent event) {
        if (!OrderCreated.EVENT_TYPE.equals(event.eventType())) {
            return;
        }
        Attempt attempt = new Attempt();
        // Registered first, so that a failure of the commit itself is counted too.
        TransactionSynchronizationManager.registerSynchronization(attempt);
        try (MDC.MDCCloseable ignored = MDC.putCloseable(CorrelationId.MDC_KEY, event.correlationId())) {
            OrderCreated order = read(event);
            // Before the Inbox: a second delivery of the event waits there for the first one.
            repository.limitWrites();
            inbox.executeOnce(CONSUMER_GROUP, event,
                    () -> attempt.result = cart.deductItems(order.customerId(), order.items()));
        } catch (NonRetryableEventException ex) {
            attempt.failure = DeductionFailure.INVALID_EVENT;
            throw ex;
        } catch (RuntimeException ex) {
            metrics.countLockTimeout(Operation.DEDUCT, ex);
            throw ex;
        }
    }

    /** One delivery, counted when its transaction ends. */
    private final class Attempt implements TransactionSynchronization {

        /** Null for a redelivery. */
        private CartMetrics.Deduction result;
        private DeductionFailure failure = DeductionFailure.ERROR;

        @Override
        public void afterCompletion(int status) {
            if (status != STATUS_COMMITTED) {
                metrics.deductionFailed(failure);
            } else if (result != null) {
                metrics.deducted(result);
            }
        }
    }

    private OrderCreated read(OutboxEvent event) {
        if (event.schemaVersion() != OrderCreated.SCHEMA_VERSION) {
            throw invalid(event, "unsupported schema version " + event.schemaVersion(), null);
        }
        JsonNode envelope;
        try {
            envelope = objectMapper.readTree(event.payload());
        } catch (JacksonException ex) {
            throw invalid(event, "malformed payload", ex);
        }
        JsonNode data = envelope.path("data");
        JsonNode customer = data.path("customerId");
        if (!customer.isString() || customer.stringValue().isBlank()
                || customer.stringValue().length() > MAX_CUSTOMER_ID) {
            throw invalid(event, "customerId is missing or too long", null);
        }
        JsonNode lines = data.path("items");
        if (!lines.isArray() || lines.isEmpty()) {
            throw invalid(event, "items are missing or empty", null);
        }
        List<OrderCreated.Item> items = new ArrayList<>(lines.size());
        for (JsonNode line : lines) {
            JsonNode sku = line.path("skuId");
            JsonNode quantity = line.path("quantity");
            if (!sku.isString() || !SkuIds.isValid(sku.stringValue())) {
                throw invalid(event, "skuId is missing or malformed", null);
            }
            if (!quantity.isInt() || quantity.intValue() < 1) {
                throw invalid(event, "quantity must be a positive integer", null);
            }
            items.add(new OrderCreated.Item(sku.stringValue(), quantity.intValue()));
        }
        return new OrderCreated(customer.stringValue(), items);
    }

    /** Redelivery cannot fix the event: the relay moves it straight to FAILED and raises the alert. */
    private static NonRetryableEventException invalid(OutboxEvent event, String reason, Throwable cause) {
        return new NonRetryableEventException(
                "Cannot deduct the cart for " + event.eventType() + " " + event.eventId() + ": " + reason, cause);
    }
}

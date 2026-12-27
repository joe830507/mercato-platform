package io.github.joe830507.mercato.inventory.api;

import io.github.joe830507.mercato.libs.eventenvelope.EventTopics;
import java.util.Arrays;
import java.util.Optional;

/**
 * Inventory commands accepted as events. The sender writes them to the Outbox in the same
 * transaction as the order state change that decided them:
 *
 * <ul>
 *   <li>topic {@link #TOPIC}, event type {@link #eventType()}, schema version {@link #SCHEMA_VERSION}
 *   <li>{@code data} is an {@link InventoryCommand}
 *   <li>{@code checkoutId} and {@code partitionKey} are the checkout ID
 * </ul>
 */
public enum InventoryCommandType {

    /** See {@link InventoryModuleApi#commit}. */
    COMMIT("commit_reservation"),
    /** See {@link InventoryModuleApi#release}. */
    RELEASE("release_reservation"),
    /** See {@link InventoryModuleApi#cancelRestock}. */
    CANCEL_RESTOCK("cancel_restock");

    /** Shared with order events, so commands stay in order with everything else about a checkout. */
    public static final String TOPIC = EventTopics.ORDER_EVENTS_V1;
    public static final int SCHEMA_VERSION = 1;
    /** Reserved for inventory commands; any other event type under it is an error. */
    public static final String EVENT_TYPE_PREFIX = "mercato.inventory.";

    private final String eventType;

    InventoryCommandType(String name) {
        this.eventType = "mercato.inventory." + name;
    }

    public String eventType() {
        return eventType;
    }

    public static Optional<InventoryCommandType> fromEventType(String eventType) {
        return Arrays.stream(values()).filter(type -> type.eventType.equals(eventType)).findFirst();
    }
}

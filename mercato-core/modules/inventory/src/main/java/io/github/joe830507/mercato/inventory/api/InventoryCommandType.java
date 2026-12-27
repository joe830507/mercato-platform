package io.github.joe830507.mercato.inventory.api;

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

    /** Only inventory consumes it, so no other consumer's failure can hold back a stock command. */
    public static final String TOPIC = "mercato.inventory.commands.v1";
    public static final int SCHEMA_VERSION = 1;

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

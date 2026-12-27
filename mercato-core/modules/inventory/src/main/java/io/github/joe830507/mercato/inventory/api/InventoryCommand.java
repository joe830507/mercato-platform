package io.github.joe830507.mercato.inventory.api;

/** Event {@code data} shared by all {@link InventoryCommandType}s. */
public record InventoryCommand(String checkoutId) {

    public InventoryCommand {
        if (checkoutId == null || checkoutId.isBlank()) {
            throw new IllegalArgumentException("checkoutId must not be blank");
        }
    }
}

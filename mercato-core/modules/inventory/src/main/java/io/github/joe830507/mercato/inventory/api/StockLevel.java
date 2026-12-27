package io.github.joe830507.mercato.inventory.api;

/** Snapshot for display. Never decide a sale on it; only {@code reserve} can do that. */
public record StockLevel(String skuId, String sellerId, int availableQty, int reservedQty) {
}

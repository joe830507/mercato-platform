package io.github.joe830507.mercato.inventory.api;

import java.time.Instant;

/** Snapshot for display. Never decide a sale on it; only {@code reserve} can do that. */
public record StockLevel(String skuId, String sellerId, int availableQty, int reservedQty, Instant updatedAt) {
}

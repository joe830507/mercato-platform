package io.github.joe830507.mercato.inventory.api;

/**
 * Manual stock change.
 *
 * @param adjustmentId idempotency key chosen by the caller
 * @param quantityDelta non-zero, at most {@value #MAX_QUANTITY_DELTA} either way; negative removes
 *     available stock
 * @param reason stored without surrounding whitespace, then {@value #MIN_REASON_LENGTH} to
 *     {@value #MAX_REASON_LENGTH} Unicode characters and no control characters; never personal data,
 *     because the ledger cannot be changed
 * @param actorId account of the employee making the change
 * @param correlationId ID of the request making the change
 */
public record StockAdjustment(
        String adjustmentId,
        String sellerId,
        String skuId,
        int quantityDelta,
        String reason,
        String actorId,
        String correlationId
) {

    public static final int MAX_QUANTITY_DELTA = 100_000;
    public static final int MIN_REASON_LENGTH = 5;
    public static final int MAX_REASON_LENGTH = 500;

    public StockAdjustment {
        requireText(adjustmentId, "adjustmentId");
        requireText(sellerId, "sellerId");
        requireText(skuId, "skuId");
        requireText(reason, "reason");
        requireText(actorId, "actorId");
        requireText(correlationId, "correlationId");
        if (quantityDelta == 0 || quantityDelta < -MAX_QUANTITY_DELTA || quantityDelta > MAX_QUANTITY_DELTA) {
            throw new IllegalArgumentException("quantityDelta must be non-zero and within " + MAX_QUANTITY_DELTA);
        }
        reason = reason.strip();
        int length = reason.codePointCount(0, reason.length());
        if (length < MIN_REASON_LENGTH || length > MAX_REASON_LENGTH
                || reason.codePoints().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("reason must be " + MIN_REASON_LENGTH + " to " + MAX_REASON_LENGTH
                    + " characters without control characters");
        }
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}

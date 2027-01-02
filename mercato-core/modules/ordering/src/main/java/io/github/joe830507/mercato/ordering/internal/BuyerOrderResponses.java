package io.github.joe830507.mercato.ordering.internal;

import java.time.Instant;
import java.util.List;

/**
 * Response DTOs for buyer order list and detail endpoints
 * ({@code GET /api/v1/orders}, {@code GET /api/v1/orders/{orderId}}).
 */
final class BuyerOrderResponses {

    private BuyerOrderResponses() {
    }

    enum CancelledBy {
        BUYER,
        PLATFORM
    }

    record BuyerOrderPage(
            List<BuyerOrderSummary> items,
            String nextCursor,
            boolean hasMore
    ) {
    }

    record BuyerOrderSummary(
            String orderId,
            String orderNo,
            OrderStatus status,
            String currency,
            long totalAmountMinor,
            Instant createdAt,
            Instant paymentDeadlineAt,
            OrderItemView firstItem,
            int distinctSkuCount
    ) {
    }

    record BuyerOrderDetail(
            String orderId,
            String orderNo,
            String checkoutId,
            OrderStatus status,
            String currency,
            long subtotalMinor,
            long shippingFeeMinor,
            long discountAmountMinor,
            long totalAmountMinor,
            Instant createdAt,
            Instant paymentDeadlineAt,
            Instant paidAt,
            Instant shippedAt,
            Instant deliveredAt,
            Instant completedAt,
            List<OrderItemView> items,
            RecipientView recipient,
            ShipmentView shipment,
            List<BuyerOrderHistoryEntry> history,
            BuyerOrderCancellation cancellation
    ) {
    }

    record OrderItemView(
            String skuId,
            String productId,
            String productTitle,
            String specName,
            List<OrderItemAttributeView> attributes,
            long unitPriceMinor,
            int quantity,
            long subtotalMinor
    ) {
    }

    record OrderItemAttributeView(
            String name,
            String value
    ) {
    }

    /**
     * Recipient snapshot read exclusively from {@code order_recipients}.
     * Overrides {@link #toString()} so recipient PII can never leak into logs.
     */
    record RecipientView(
            String name,
            String phone,
            String address
    ) {
        @Override
        public String toString() {
            return "RecipientView[redacted]";
        }
    }

    record ShipmentView(
            String carrier,
            String trackingNumber
    ) {
    }

    record BuyerOrderHistoryEntry(
            OrderStatus status,
            Instant occurredAt
    ) {
    }

    record BuyerOrderCancellation(
            CancelledBy cancelledBy,
            String reason
    ) {
    }
}

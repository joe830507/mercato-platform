package io.github.joe830507.mercato.ordering.internal;

import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.BuyerOrderDetailRow;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.BuyerOrderFilter;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.BuyerOrderSummaryRow;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.CursorPosition;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.OrderItemRow;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.RecipientRow;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.StatusHistoryRow;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.BuyerOrderCancellation;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.BuyerOrderDetail;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.BuyerOrderHistoryEntry;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.BuyerOrderPage;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.BuyerOrderSummary;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.CancelledBy;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.OrderItemAttributeView;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.OrderItemView;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.RecipientView;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.ShipmentView;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Read-only query service for buyer order list and detail (OR4b).
 * Runs inside a read-only {@code REPEATABLE READ} transaction bounded by a 10s transaction timeout
 * and a 5s {@code statement_timeout} (docs/design/ordering.md Section 9), so multi-statement
 * reads (order, items, recipient, history) always observe one consistent snapshot.
 */
@Service
class BuyerOrderQueryService {

    private static final int READ_TX_TIMEOUT_SECONDS = 10;
    private static final TypeReference<List<OrderItemAttributeView>> ATTRIBUTE_LIST_TYPE = new TypeReference<>() {
    };

    private final BuyerOrderQueryRepository repository;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate readTransaction;

    BuyerOrderQueryService(
            BuyerOrderQueryRepository repository,
            ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager
    ) {
        this.repository = repository;
        this.objectMapper = objectMapper;
        this.readTransaction = new TransactionTemplate(transactionManager);
        this.readTransaction.setReadOnly(true);
        this.readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.readTransaction.setTimeout(READ_TX_TIMEOUT_SECONDS);
    }

    BuyerOrderPage listOrders(String buyerId, BuyerOrderFilter filter, CursorPosition after, int size) {
        return readTransaction.execute(tx -> {
            repository.limitQueryWait();
            List<BuyerOrderSummaryRow> found = repository.listBuyerOrders(buyerId, filter, after, size + 1);
            if (found.isEmpty()) {
                return new BuyerOrderPage(List.of(), null, false);
            }

            boolean hasMore = found.size() > size;
            List<BuyerOrderSummaryRow> pageRows = hasMore ? found.subList(0, size) : found;
            List<String> orderIds = pageRows.stream().map(BuyerOrderSummaryRow::orderId).toList();

            Map<String, Integer> skuCounts = repository.findDistinctSkuCounts(orderIds);
            Map<String, OrderItemRow> firstItems = repository.findFirstItems(orderIds);

            List<BuyerOrderSummary> summaries = pageRows.stream()
                    .map(row -> toSummary(row, firstItems.get(row.orderId()), skuCounts.get(row.orderId())))
                    .toList();

            BuyerOrderSummaryRow last = pageRows.getLast();
            String nextCursor = hasMore
                    ? BuyerOrderCursor.encode(new CursorPosition(last.createdAt(), last.orderId()), buyerId, filter)
                    : null;
            return new BuyerOrderPage(summaries, nextCursor, hasMore);
        });
    }

    BuyerOrderDetail getOrder(String buyerId, String orderId) {
        return readTransaction.execute(tx -> {
            repository.limitQueryWait();
            BuyerOrderDetailRow order = repository.findBuyerOrder(buyerId, orderId)
                    .orElseThrow(BuyerOrderProblem::notFound);

            List<OrderItemRow> itemRows = repository.findOrderItems(order.orderId());
            if (itemRows.isEmpty()) {
                throw new IllegalStateException("Order has no item rows: " + order.orderId());
            }
            RecipientRow recipientRow = repository.findOrderRecipient(order.orderId())
                    .orElseThrow(() -> new IllegalStateException("Order has no recipient row: " + order.orderId()));
            List<StatusHistoryRow> historyRows = repository.findOrderStatusHistory(order.orderId());

            List<OrderItemView> items = itemRows.stream().map(this::toItemView).toList();
            RecipientView recipient = new RecipientView(
                    recipientRow.name(), recipientRow.phone(), recipientRow.address());
            ShipmentView shipment = order.carrier() == null
                    ? null
                    : new ShipmentView(order.carrier(), order.trackingNumber());
            List<BuyerOrderHistoryEntry> history = historyRows.stream()
                    .map(h -> new BuyerOrderHistoryEntry(h.toStatus(), h.occurredAt()))
                    .toList();
            BuyerOrderCancellation cancellation = extractCancellation(historyRows);

            return new BuyerOrderDetail(
                    order.orderId(),
                    order.orderNo(),
                    order.checkoutId(),
                    order.status(),
                    order.currency(),
                    order.subtotalMinor(),
                    order.shippingFeeMinor(),
                    order.discountAmountMinor(),
                    order.totalAmountMinor(),
                    order.createdAt(),
                    order.paymentDeadlineAt(),
                    order.paidAt(),
                    order.shippedAt(),
                    order.deliveredAt(),
                    order.completedAt(),
                    items,
                    recipient,
                    shipment,
                    history,
                    cancellation
            );
        });
    }

    private BuyerOrderSummary toSummary(BuyerOrderSummaryRow row, OrderItemRow firstItem, Integer distinctSkuCount) {
        if (firstItem == null || distinctSkuCount == null || distinctSkuCount < 1) {
            throw new IllegalStateException("Order has no item rows: " + row.orderId());
        }
        return new BuyerOrderSummary(
                row.orderId(),
                row.orderNo(),
                row.status(),
                row.currency(),
                row.totalAmountMinor(),
                row.createdAt(),
                row.paymentDeadlineAt(),
                toItemView(firstItem),
                distinctSkuCount
        );
    }

    private OrderItemView toItemView(OrderItemRow row) {
        return new OrderItemView(
                row.skuId(),
                row.productId(),
                row.productTitle(),
                row.specName(),
                parseAttributes(row.attributesJson(), row.orderId(), row.skuId()),
                row.unitPriceMinor(),
                row.quantity(),
                row.subtotalMinor()
        );
    }

    private List<OrderItemAttributeView> parseAttributes(String json, String orderId, String skuId) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<OrderItemAttributeView> parsed = objectMapper.readValue(json, ATTRIBUTE_LIST_TYPE);
            return parsed == null ? List.of() : parsed;
        } catch (JacksonException ex) {
            throw new IllegalStateException(
                    "Invalid attributes JSON for orderId=" + orderId + " skuId=" + skuId, ex);
        }
    }

    /**
     * Derives buyer-visible cancellation info from status history (docs/design/ordering.md Section 8.3):
     * buyer cancellations expose {@code BUYER} and the buyer's own reason;
     * staff cancellations expose {@code PLATFORM} with {@code reason = null} (never staff reason or ID).
     */
    private static BuyerOrderCancellation extractCancellation(List<StatusHistoryRow> history) {
        for (StatusHistoryRow entry : history) {
            if (entry.trigger() == OrderTrigger.BUYER_CANCEL) {
                return new BuyerOrderCancellation(CancelledBy.BUYER, entry.reason());
            }
            if (entry.trigger() == OrderTrigger.STAFF_CANCEL) {
                return new BuyerOrderCancellation(CancelledBy.PLATFORM, null);
            }
        }
        return null;
    }
}

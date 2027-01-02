package io.github.joe830507.mercato.ordering.internal;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.BuyerOrderFilter;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.CursorPosition;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.BuyerOrderDetail;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.BuyerOrderPage;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only buyer order endpoints: {@code GET /api/v1/orders} and {@code GET /api/v1/orders/{orderId}}.
 *
 * <p>Buyer identity is taken exclusively from the authenticated JWT subject via {@link ActorContext}.
 * All responses include {@code Cache-Control: no-store}.
 */
@RestController
@RequestMapping("/api/v1/orders")
@PreAuthorize("hasAuthority('" + Permissions.ORDER_OWN_READ + "')")
class BuyerOrderController {

    private final BuyerOrderQueryService queryService;
    private final ActorContext actorContext;

    BuyerOrderController(BuyerOrderQueryService queryService, ActorContext actorContext) {
        this.queryService = queryService;
        this.actorContext = actorContext;
    }

    @GetMapping
    ResponseEntity<BuyerOrderPage> listMyOrders(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String orderNo,
            @RequestParam(required = false) String size,
            @RequestParam(required = false) String cursor
    ) {
        String buyerId = buyerId();
        OrderStatus parsedStatus = OrderInput.parseStatus(status);
        String validatedOrderNo = OrderInput.validateOrderNo(orderNo);
        int parsedSize = OrderInput.parseSize(size);

        BuyerOrderFilter filter = new BuyerOrderFilter(parsedStatus, validatedOrderNo);
        CursorPosition after = (cursor == null || cursor.isEmpty())
                ? null
                : BuyerOrderCursor.decode(cursor, buyerId, filter);

        BuyerOrderPage page = queryService.listOrders(buyerId, filter, after, parsedSize);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(page);
    }

    @GetMapping("/{orderId}")
    ResponseEntity<BuyerOrderDetail> getMyOrder(@PathVariable String orderId) {
        String buyerId = buyerId();
        OrderInput.validateId(orderId);
        BuyerOrderDetail detail = queryService.getOrder(buyerId, orderId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(detail);
    }

    private String buyerId() {
        return actorContext.requirePermission(Permissions.ORDER_OWN_READ).subjectId();
    }
}

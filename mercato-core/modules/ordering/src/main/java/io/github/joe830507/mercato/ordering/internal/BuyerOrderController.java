package io.github.joe830507.mercato.ordering.internal;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.Permissions;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.BuyerOrderFilter;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderQueryRepository.CursorPosition;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.BuyerOrderDetail;
import io.github.joe830507.mercato.ordering.internal.BuyerOrderResponses.BuyerOrderPage;
import java.util.regex.Pattern;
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

    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_ORDER_NO_LENGTH = 64;
    private static final Pattern ORDER_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");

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
        OrderStatus parsedStatus = parseStatus(status);
        String validatedOrderNo = validateOrderNo(orderNo);
        int parsedSize = parseSize(size);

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
        if (orderId == null || !ORDER_ID_PATTERN.matcher(orderId).matches()) {
            throw BuyerOrderProblem.invalid(
                    "orderId",
                    "INVALID_FORMAT",
                    "orderId must be 1 to 64 letters, digits, _ or -"
            );
        }
        BuyerOrderDetail detail = queryService.getOrder(buyerId, orderId);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(detail);
    }

    private String buyerId() {
        return actorContext.requirePermission(Permissions.ORDER_OWN_READ).subjectId();
    }

    private static OrderStatus parseStatus(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        try {
            return OrderStatus.valueOf(raw);
        } catch (IllegalArgumentException ex) {
            throw BuyerOrderProblem.invalid("status", "INVALID_VALUE", "status must be a valid OrderStatus");
        }
    }

    private static String validateOrderNo(String raw) {
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        if (raw.length() > MAX_ORDER_NO_LENGTH || raw.codePoints().anyMatch(Character::isISOControl)) {
            throw BuyerOrderProblem.invalid(
                    "orderNo",
                    "INVALID_FORMAT",
                    "orderNo must be at most 64 non-control characters"
            );
        }
        return raw;
    }

    private static int parseSize(String raw) {
        if (raw == null || raw.isEmpty()) {
            return DEFAULT_PAGE_SIZE;
        }
        try {
            int parsed = Integer.parseInt(raw);
            if (parsed < 1 || parsed > MAX_PAGE_SIZE) {
                throw BuyerOrderProblem.invalid(
                        "size",
                        "INVALID_VALUE",
                        "size must be an integer between 1 and " + MAX_PAGE_SIZE
                );
            }
            return parsed;
        } catch (NumberFormatException ex) {
            throw BuyerOrderProblem.invalid(
                    "size",
                    "INVALID_VALUE",
                    "size must be an integer between 1 and " + MAX_PAGE_SIZE
            );
        }
    }
}

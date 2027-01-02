package io.github.joe830507.mercato.ordering.internal;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;

/**
 * HTTP problem raised by order endpoints.
 * Reasons must never echo caller-supplied input values.
 */
final class BuyerOrderProblem extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final Map<String, Object> details;

    private BuyerOrderProblem(
            HttpStatus status,
            String code,
            String message,
            Map<String, Object> details,
            Throwable cause
    ) {
        super(message, cause);
        this.status = status;
        this.code = code;
        this.details = details;
    }

    static BuyerOrderProblem invalid(String field, String fieldCode, String reason) {
        return new BuyerOrderProblem(
                HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST",
                reason,
                Map.of("errors", List.of(Map.of("field", field, "code", fieldCode, "reason", reason))),
                null
        );
    }

    static BuyerOrderProblem conflict(OrderStatus status, OrderTrigger action) {
        return new BuyerOrderProblem(HttpStatus.CONFLICT, "INVALID_STATUS_TRANSITION",
                "Order cannot perform this action", Map.of("currentStatus", status, "action", action), null);
    }

    static BuyerOrderProblem notFound() {
        return new BuyerOrderProblem(
                HttpStatus.NOT_FOUND,
                "NOT_FOUND",
                "Order not found",
                Map.of(),
                null
        );
    }

    static BuyerOrderProblem unavailable(Throwable cause) {
        return new BuyerOrderProblem(
                HttpStatus.SERVICE_UNAVAILABLE,
                "SERVICE_UNAVAILABLE",
                "Order operation is temporarily unavailable; please try again",
                Map.of(),
                cause
        );
    }

    HttpStatus status() {
        return status;
    }

    String code() {
        return code;
    }

    Map<String, Object> details() {
        return details;
    }
}

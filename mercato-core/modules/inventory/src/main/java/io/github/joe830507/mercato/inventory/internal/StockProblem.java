package io.github.joe830507.mercato.inventory.internal;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;

final class StockProblem extends RuntimeException {

    final HttpStatus status;
    final String code;
    final Map<String, Object> details;

    StockProblem(HttpStatus status, String code, String message, Map<String, Object> details) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details;
    }

    static StockProblem invalid(String field, String code, String reason) {
        return new StockProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Invalid request",
                Map.of("errors", List.of(Map.of("field", field, "code", code, "reason", reason))));
    }

    static StockProblem missingSku() {
        return new StockProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "SKU not found", Map.of());
    }
}

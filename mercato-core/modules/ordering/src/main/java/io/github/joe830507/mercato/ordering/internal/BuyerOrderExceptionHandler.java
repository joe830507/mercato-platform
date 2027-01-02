package io.github.joe830507.mercato.ordering.internal;

import io.github.joe830507.mercato.libs.observability.CorrelationId;
import java.net.URI;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * RFC 9457 problems for order reads and fulfillment operations.
 * security and fallback errors are handled by IAM's advice.
 */
@RestControllerAdvice(assignableTypes = {BuyerOrderController.class, AdminOrderController.class, FulfillmentController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
class BuyerOrderExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(BuyerOrderExceptionHandler.class);

    @ExceptionHandler(BuyerOrderProblem.class)
    ResponseEntity<ProblemDetail> handleProblem(BuyerOrderProblem ex) {
        if (ex.status() == HttpStatus.SERVICE_UNAVAILABLE) {
            log.error("Order operation unavailable correlation_id={} {}",
                    CorrelationId.current(), OrderFailureLog.describe(ex.getCause()));
        }
        return problem(ex.status(), ex.code(), ex.getMessage(), ex.details());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ProblemDetail> malformedBody() {
        return problem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "Invalid shipment body", Map.of());
    }

    // A failed commit can leave the outcome unknown. Do not advertise a retryable database failure.
    @ExceptionHandler(OrderStateMachine.UnknownCommit.class)
    ResponseEntity<ProblemDetail> transactionFailure(OrderStateMachine.UnknownCommit failure) {
        log.error("Order UNKNOWN_COMMIT correlation_id={} {}",
                CorrelationId.current(), OrderFailureLog.describe(failure));
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "Order transaction failed", Map.of());
    }

    @ExceptionHandler({
            DataAccessException.class,
            org.jooq.exception.DataAccessException.class,
            TransactionException.class
    })
    ResponseEntity<ProblemDetail> handleDatabaseFailure(RuntimeException ex) {
        return handleProblem(BuyerOrderProblem.unavailable(ex));
    }

    private static ResponseEntity<ProblemDetail> problem(
            HttpStatus status,
            String code,
            String message,
            Map<String, Object> details
    ) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, message);
        problem.setTitle(status.getReasonPhrase());
        problem.setType(URI.create("https://mercato.dev/problems/" + code.toLowerCase(Locale.ROOT).replace('_', '-')));
        problem.setProperty("code", code);
        problem.setProperty("correlationId", CorrelationId.current());
        problem.setProperty("details", details);
        return ResponseEntity.status(status)
                .cacheControl(CacheControl.noStore())
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }
}

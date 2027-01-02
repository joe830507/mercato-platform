package io.github.joe830507.mercato.cart.internal;

import io.github.joe830507.mercato.libs.observability.CorrelationId;
import java.net.URI;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** Problem details of the cart API; everything not handled here is left to the IAM module's advice. */
@RestControllerAdvice(assignableTypes = CartController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class CartExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(CartExceptionHandler.class);

    private final CartMetrics metrics;

    CartExceptionHandler(CartMetrics metrics) {
        this.metrics = metrics;
    }

    @ExceptionHandler(CartProblem.class)
    ResponseEntity<ProblemDetail> rejected(CartProblem ex) {
        if (ex.rejection() != null) {
            metrics.rejected(ex.rejection());
        }
        if (ex.status() == HttpStatus.SERVICE_UNAVAILABLE) {
            log.error("Cart unavailable (correlation_id={})", CorrelationId.current(), ex.getCause());
        }
        return problem(ex.status(), ex.code(), ex.getMessage(), ex.details());
    }

    /** The cart's own database. Commits that fail are reported as {@link CommitOutcomeUnknownException}. */
    @ExceptionHandler({DataAccessException.class, org.jooq.exception.DataAccessException.class,
            TransactionException.class})
    ResponseEntity<ProblemDetail> databaseFailed(RuntimeException failure) {
        return rejected(CartProblem.unavailable(failure));
    }

    /**
     * Must be handled here: Spring also matches handlers by cause, so the database failure inside would
     * otherwise be answered with {@code 503}.
     */
    @ExceptionHandler(CommitOutcomeUnknownException.class)
    ResponseEntity<ProblemDetail> commitUnknown(CommitOutcomeUnknownException failure) {
        log.error("Cart commit outcome unknown (correlation_id={})", CorrelationId.current(), failure);
        return problem(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL_ERROR", "An unexpected error occurred", Map.of());
    }

    private static ResponseEntity<ProblemDetail> problem(
            HttpStatus status, String code, String message, Map<String, Object> details) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, message);
        problem.setTitle(status.getReasonPhrase());
        problem.setType(URI.create("https://mercato.dev/problems/" + code.toLowerCase(Locale.ROOT).replace('_', '-')));
        problem.setProperty("code", code);
        problem.setProperty("correlationId", CorrelationId.current());
        problem.setProperty("details", details);
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
    }
}

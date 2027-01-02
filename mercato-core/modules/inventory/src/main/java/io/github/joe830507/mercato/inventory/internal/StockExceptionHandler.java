package io.github.joe830507.mercato.inventory.internal;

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

@RestControllerAdvice(assignableTypes = AdminStockController.class)
@Order(Ordered.HIGHEST_PRECEDENCE)
class StockExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(StockExceptionHandler.class);

    @ExceptionHandler({DataAccessException.class, org.jooq.exception.DataAccessException.class, TransactionException.class})
    ResponseEntity<ProblemDetail> unavailable(RuntimeException failure) {
        log.error("Stock database failure (correlation_id={})", CorrelationId.current(), failure);
        return rejected(new StockProblem(HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE",
                "Stock service unavailable", Map.of()));
    }

    @ExceptionHandler(StockProblem.class)
    ResponseEntity<ProblemDetail> rejected(StockProblem ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(ex.status, ex.getMessage());
        problem.setTitle(ex.status.getReasonPhrase());
        problem.setType(URI.create("https://mercato.dev/problems/" + ex.code.toLowerCase(Locale.ROOT).replace('_', '-')));
        problem.setProperty("code", ex.code);
        problem.setProperty("correlationId", CorrelationId.current());
        problem.setProperty("details", ex.details);
        return ResponseEntity.status(ex.status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
    }
}

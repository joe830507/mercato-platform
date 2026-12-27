package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.api.ResourceNotFoundException;
import io.github.joe830507.mercato.iam.internal.security.CorrelationIdFilter;
import io.github.joe830507.mercato.libs.outbox.OutboxEventNotFoundException;
import io.github.joe830507.mercato.libs.outbox.OutboxReplayNotAllowedException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * Translates IAM and Outbox replay exceptions into RFC 9457 {@code application/problem+json} responses.
 */
@RestControllerAdvice(basePackages = "io.github.joe830507.mercato.iam.internal.web")
public class IamExceptionHandler {

    @ExceptionHandler(ResourceNotFoundException.class)
    public ResponseEntity<ProblemDetail> handleResourceNotFound(
            ResourceNotFoundException ex,
            HttpServletRequest request
    ) {
        ProblemDetail problem = ProblemDetails.of(
                HttpStatus.NOT_FOUND,
                "NOT_FOUND",
                "Not Found",
                ex.getMessage(),
                CorrelationIdFilter.resolve(request)
        );
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    @ExceptionHandler(OutboxEventNotFoundException.class)
    public ResponseEntity<ProblemDetail> handleOutboxEventNotFound(
            OutboxEventNotFoundException ex,
            HttpServletRequest request
    ) {
        ProblemDetail problem = ProblemDetails.of(
                HttpStatus.NOT_FOUND,
                "NOT_FOUND",
                "Not Found",
                ex.getMessage(),
                CorrelationIdFilter.resolve(request),
                Map.of("eventId", ex.getEventId().toString())
        );
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    @ExceptionHandler(OutboxReplayNotAllowedException.class)
    public ResponseEntity<ProblemDetail> handleOutboxReplayNotAllowed(
            OutboxReplayNotAllowedException ex,
            HttpServletRequest request
    ) {
        ProblemDetail problem = ProblemDetails.of(
                HttpStatus.CONFLICT,
                "EVENT_NOT_FAILED",
                "Event Not Failed",
                ex.getMessage(),
                CorrelationIdFilter.resolve(request),
                Map.of(
                        "eventId", ex.getEventId().toString(),
                        "currentStatus", ex.getCurrentStatus().name()
                )
        );
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ProblemDetail> handleIllegalArgument(
            IllegalArgumentException ex,
            HttpServletRequest request
    ) {
        ProblemDetail problem = ProblemDetails.of(
                HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST",
                "Bad Request",
                ex.getMessage(),
                CorrelationIdFilter.resolve(request)
        );
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ProblemDetail> handleTypeMismatch(
            MethodArgumentTypeMismatchException ex,
            HttpServletRequest request
    ) {
        ProblemDetail problem = ProblemDetails.of(
                HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST",
                "Bad Request",
                "Invalid parameter: " + ex.getName(),
                CorrelationIdFilter.resolve(request),
                Map.of("parameter", ex.getName())
        );
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }
}

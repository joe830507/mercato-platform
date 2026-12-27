package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.api.ResourceNotFoundException;
import io.github.joe830507.mercato.iam.internal.security.CorrelationIdFilter;
import io.github.joe830507.mercato.libs.outbox.OutboxEventNotFoundException;
import io.github.joe830507.mercato.libs.outbox.OutboxReplayNotAllowedException;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * Translates exceptions into RFC 9457 {@code application/problem+json} responses so controller
 * errors return clean {@code 400}/{@code 404}/{@code 409}/{@code 500} payloads instead of
 * falling through to {@code /error}. Spring Security exceptions are rethrown untouched.
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class IamExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(IamExceptionHandler.class);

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

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ProblemDetail> handleMessageNotReadable(
            HttpMessageNotReadableException ex,
            HttpServletRequest request
    ) {
        ProblemDetail problem = ProblemDetails.of(
                HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST",
                "Bad Request",
                "Malformed request body",
                CorrelationIdFilter.resolve(request)
        );
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ProblemDetail> handleMissingParameter(
            MissingServletRequestParameterException ex,
            HttpServletRequest request
    ) {
        ProblemDetail problem = ProblemDetails.of(
                HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST",
                "Bad Request",
                "Missing required parameter: " + ex.getParameterName(),
                CorrelationIdFilter.resolve(request),
                Map.of("parameter", ex.getParameterName())
        );
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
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

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ProblemDetail> handleUnexpectedException(
            Exception ex,
            HttpServletRequest request
    ) throws Exception {
        // Rethrow Spring Security exceptions (AccessDeniedException includes AuthorizationDeniedException
        // in Spring Security 7) so the security filter chain produces proper 401/403 responses.
        if (ex instanceof AccessDeniedException || ex instanceof AuthenticationException) {
            throw ex;
        }

        String correlationId = CorrelationIdFilter.resolve(request);
        log.error(
                "Unhandled exception for {} {} (correlationId={})",
                request.getMethod(),
                request.getRequestURI(),
                correlationId,
                ex
        );

        ProblemDetail problem = ProblemDetails.of(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR",
                "Internal Server Error",
                "An unexpected error occurred",
                correlationId
        );
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }
}

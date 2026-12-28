package io.github.joe830507.mercato.iam.internal.web;

import io.github.joe830507.mercato.iam.api.ActorContext;
import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.api.ResourceNotFoundException;
import io.github.joe830507.mercato.iam.internal.security.CorrelationIdFilter;
import io.github.joe830507.mercato.iam.internal.security.LogSanitizer;
import io.github.joe830507.mercato.iam.internal.security.MercatoAccessDeniedHandler;
import io.github.joe830507.mercato.libs.outbox.OutboxEventNotFoundException;
import io.github.joe830507.mercato.libs.outbox.OutboxReplayNotAllowedException;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Translates MVC and domain exceptions into RFC 9457 {@code application/problem+json} responses.
 * Spring Security exceptions are rethrown untouched; authenticated admin {@code 404}/{@code 405}
 * rejections are audited via {@link AuditLogWriter#recordDenied(AuditLogEntry)}.
 */
@RestControllerAdvice
@Order(Ordered.LOWEST_PRECEDENCE)
public class IamExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(IamExceptionHandler.class);
    private static final String ADMIN_PATH_PREFIX = "/api/v1/admin";
    /**
     * Thrown by Tomcat 11 while reading parameters it cannot decode (e.g. {@code %zz}). Matched by name so
     * that this module does not depend on the servlet container.
     */
    private static final String TOMCAT_INVALID_PARAMETER_EXCEPTION =
            "org.apache.tomcat.util.http.InvalidParameterException";
    /** Tomcat's multipart parser; matched by name for the same reason. */
    private static final String TOMCAT_MULTIPART_PACKAGE = "org.apache.tomcat.util.http.fileupload.";
    /** Wraps any I/O error, including those of the server's own disk, so by itself it proves nothing. */
    private static final String TOMCAT_MULTIPART_IO_EXCEPTION =
            TOMCAT_MULTIPART_PACKAGE + "impl.IOFileUploadException";

    private final AuditLogWriter auditLogWriter;
    private final ActorContext actorContext;
    private final Counter auditWriteFailedCounter;

    public IamExceptionHandler(
            AuditLogWriter auditLogWriter,
            ActorContext actorContext,
            MeterRegistry meterRegistry
    ) {
        this.auditLogWriter = Objects.requireNonNull(auditLogWriter, "auditLogWriter must not be null");
        this.actorContext = Objects.requireNonNull(actorContext, "actorContext must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.auditWriteFailedCounter = Counter.builder(MercatoAccessDeniedHandler.AUDIT_WRITE_FAILED_METRIC)
                .description("Total number of failed audit log writes")
                .register(meterRegistry);
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    public ResponseEntity<ProblemDetail> handleNotFound(
            Exception ex,
            HttpServletRequest request
    ) {
        String correlationId = CorrelationIdFilter.resolve(request);
        recordAdminDeniedIfAuthenticated(request, correlationId, "HTTP_NOT_FOUND", "Endpoint not found");

        ProblemDetail problem = ProblemDetails.of(
                HttpStatus.NOT_FOUND,
                "NOT_FOUND",
                "Not Found",
                "Resource not found",
                correlationId
        );
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ProblemDetail> handleMethodNotSupported(
            HttpRequestMethodNotSupportedException ex,
            HttpServletRequest request
    ) {
        String correlationId = CorrelationIdFilter.resolve(request);
        recordAdminDeniedIfAuthenticated(request, correlationId, "HTTP_METHOD_NOT_ALLOWED", "HTTP method not allowed");

        ProblemDetail problem = ProblemDetails.of(
                HttpStatus.METHOD_NOT_ALLOWED,
                "METHOD_NOT_ALLOWED",
                "Method Not Allowed",
                "HTTP method not supported for this endpoint",
                correlationId
        );
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON);
        Set<HttpMethod> supported = ex.getSupportedHttpMethods();
        if (supported != null && !supported.isEmpty()) {
            HttpHeaders headers = new HttpHeaders();
            headers.setAllow(supported);
            builder.headers(headers);
        }
        return builder.body(problem);
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    public ResponseEntity<ProblemDetail> handleMediaTypeNotSupported(
            HttpMediaTypeNotSupportedException ex,
            HttpServletRequest request
    ) {
        ProblemDetail problem = ProblemDetails.of(
                HttpStatus.UNSUPPORTED_MEDIA_TYPE,
                "UNSUPPORTED_MEDIA_TYPE",
                "Unsupported Media Type",
                "Unsupported Content-Type",
                CorrelationIdFilter.resolve(request)
        );
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    @ExceptionHandler(HttpMediaTypeNotAcceptableException.class)
    public ResponseEntity<ProblemDetail> handleMediaTypeNotAcceptable(
            HttpMediaTypeNotAcceptableException ex,
            HttpServletRequest request
    ) {
        ProblemDetail problem = ProblemDetails.of(
                HttpStatus.NOT_ACCEPTABLE,
                "NOT_ACCEPTABLE",
                "Not Acceptable",
                "Requested media type is not acceptable",
                CorrelationIdFilter.resolve(request)
        );
        return ResponseEntity.status(HttpStatus.NOT_ACCEPTABLE)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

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

    @ExceptionHandler(ServletRequestBindingException.class)
    public ResponseEntity<ProblemDetail> handleRequestBinding(
            ServletRequestBindingException ex,
            HttpServletRequest request
    ) {
        ProblemDetail problem = ProblemDetails.of(
                HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST",
                "Bad Request",
                "Missing or invalid request parameter or header",
                CorrelationIdFilter.resolve(request)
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
        if (TOMCAT_INVALID_PARAMETER_EXCEPTION.equals(ex.getClass().getName())) {
            return badRequest("Malformed request parameters", correlationId);
        }
        if (ex instanceof MultipartException multipartEx && isCausedByRequest(multipartEx)) {
            return badRequest("Invalid multipart request", correlationId);
        }

        log.error(
                "Unhandled exception for {} {} (correlation_id={})",
                LogSanitizer.sanitize(request.getMethod()),
                LogSanitizer.sanitize(request.getRequestURI()),
                LogSanitizer.sanitize(correlationId),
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

    /**
     * A multipart request the parser rejected (no boundary, truncated, over a limit) is the client's
     * fault; one that failed for another reason, such as an unwritable temporary directory, is not.
     */
    private static boolean isCausedByRequest(MultipartException ex) {
        for (Throwable cause = ex.getCause(); cause != null; cause = cause.getCause()) {
            String name = cause.getClass().getName();
            if (name.startsWith(TOMCAT_MULTIPART_PACKAGE) && !name.equals(TOMCAT_MULTIPART_IO_EXCEPTION)) {
                return true;
            }
        }
        return false;
    }

    private static ResponseEntity<ProblemDetail> badRequest(String detail, String correlationId) {
        ProblemDetail problem = ProblemDetails.of(
                HttpStatus.BAD_REQUEST,
                "INVALID_REQUEST",
                "Bad Request",
                detail,
                correlationId
        );
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .contentType(MediaType.APPLICATION_PROBLEM_JSON)
                .body(problem);
    }

    private void recordAdminDeniedIfAuthenticated(
            HttpServletRequest request,
            String correlationId,
            String action,
            String reason
    ) {
        String uri = request.getRequestURI();
        if (uri == null || !(uri.equals(ADMIN_PATH_PREFIX) || uri.startsWith(ADMIN_PATH_PREFIX + "/"))) {
            return;
        }
        Optional<AuthenticatedActor> maybeActor = actorContext.currentActor();
        if (maybeActor.isEmpty()) {
            return;
        }
        AuthenticatedActor actor = maybeActor.get();
        String method = request.getMethod() != null ? request.getMethod() : "UNKNOWN";
        String boundedPath = uri.length() > 1024 ? uri.substring(0, 1024) : uri;
        try {
            AuditLogEntry entry = AuditLogEntry.builder()
                    .actor(actor)
                    .correlationId(correlationId)
                    .action(action)
                    .resourceType("http_endpoint")
                    .resourceId(method + " " + boundedPath)
                    .reason(reason)
                    .metadata(Map.of("method", method, "path", boundedPath))
                    .build();
            auditLogWriter.recordDenied(entry);
        } catch (RuntimeException auditEx) {
            auditWriteFailedCounter.increment();
            log.error(
                    "AUDIT_WRITE_FAILURE: failed to persist DENIED audit log for {} {} (actor={}, correlation_id={})",
                    LogSanitizer.sanitize(method),
                    LogSanitizer.sanitize(boundedPath),
                    LogSanitizer.sanitize(actor.subjectId()),
                    LogSanitizer.sanitize(correlationId),
                    auditEx
            );
        }
    }
}

package io.github.joe830507.mercato.iam.internal.security;

import io.github.joe830507.mercato.iam.api.AuditLogEntry;
import io.github.joe830507.mercato.iam.api.AuditLogWriter;
import io.github.joe830507.mercato.iam.api.AuthenticatedActor;
import io.github.joe830507.mercato.iam.internal.web.ProblemDetails;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.access.AccessDeniedHandler;
import tools.jackson.databind.ObjectMapper;

/**
 * Handles HTTP {@code 403 Forbidden} responses by persisting an independent {@code DENIED}
 * audit log entry via {@link AuditLogWriter#recordDenied(AuditLogEntry)} and returning an
 * RFC 9457 {@code application/problem+json} error. If audit persistence fails, the {@code 403}
 * rejection is preserved, a structured {@code ERROR} alert is logged, and
 * {@value #AUDIT_WRITE_FAILED_METRIC} is incremented.
 *
 * <p>Only denials under {@code /api/v1/admin} are audited, whoever the caller is. Elsewhere they are just logged,
 * so a suspended buyer cannot flood the audit log. {@value #ACCESS_DENIED_METRIC} counts both.
 */
public class MercatoAccessDeniedHandler implements AccessDeniedHandler {

    public static final String AUDIT_WRITE_FAILED_METRIC = "mercato_audit_write_failed_total";
    public static final String ACCESS_DENIED_METRIC = "mercato_iam_access_denied_total";

    private static final int MAX_ACTOR_ID_LENGTH = 128;
    private static final int MAX_ACTOR_ROLE_LENGTH = 64;
    private static final int MAX_ACTOR_REALM_LENGTH = 64;
    private static final int MAX_RESOURCE_ID_LENGTH = 128;
    private static final int MAX_METADATA_PATH_LENGTH = 1024;

    private static final Logger log = LoggerFactory.getLogger(MercatoAccessDeniedHandler.class);

    private final AuditLogWriter auditLogWriter;
    private final ObjectMapper objectMapper;
    private final Counter auditWriteFailedCounter;
    private final Counter forbiddenCounter;
    private final Counter accountNotActiveCounter;

    public MercatoAccessDeniedHandler(
            AuditLogWriter auditLogWriter,
            ObjectMapper objectMapper,
            MeterRegistry meterRegistry
    ) {
        this.auditLogWriter = Objects.requireNonNull(auditLogWriter, "auditLogWriter must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.auditWriteFailedCounter = Counter.builder(AUDIT_WRITE_FAILED_METRIC)
                .description("Total number of failed audit log writes")
                .register(meterRegistry);
        this.forbiddenCounter = accessDeniedCounter("FORBIDDEN", meterRegistry);
        this.accountNotActiveCounter = accessDeniedCounter("ACCOUNT_NOT_ACTIVE", meterRegistry);
    }

    private static Counter accessDeniedCounter(String code, MeterRegistry meterRegistry) {
        return Counter.builder(ACCESS_DENIED_METRIC)
                .description("Total number of requests answered with 403")
                .tag("code", code)
                .register(meterRegistry);
    }

    @Override
    public void handle(
            HttpServletRequest request,
            HttpServletResponse response,
            AccessDeniedException accessDeniedException
    ) throws IOException {
        String correlationId = CorrelationIdFilter.resolve(request);
        String traceId = MercatoJwtAuthenticationConverter.currentTraceId();
        String method = sanitizeAndTruncate(request.getMethod(), 16);
        String boundedPath = sanitizeAndTruncate(request.getRequestURI(), MAX_METADATA_PATH_LENGTH);
        String resourceId = sanitizeAndTruncate(method + " " + boundedPath, MAX_RESOURCE_ID_LENGTH);

        String actorId = "unknown";
        String actorRole = "NONE";
        String actorRealm = "unknown";

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null) {
            if (auth.getDetails() instanceof AuthenticatedActor actor) {
                actorId = sanitizeAndTruncate(actor.subjectId(), MAX_ACTOR_ID_LENGTH);
                actorRole = sanitizeAndTruncate(actor.primaryRole(), MAX_ACTOR_ROLE_LENGTH);
                actorRealm = sanitizeAndTruncate(actor.realm().realmName(), MAX_ACTOR_REALM_LENGTH);
            } else if (auth.getName() != null && !auth.getName().isBlank()) {
                actorId = sanitizeAndTruncate(auth.getName(), MAX_ACTOR_ID_LENGTH);
            }
        }

        boolean accountNotActive = accessDeniedException instanceof AccountNotActiveException;
        (accountNotActive ? accountNotActiveCounter : forbiddenCounter).increment();
        if (!IamSecurityConfiguration.ADMIN_API.matches(request)) {
            log.warn(
                    "Access denied: code={}, method={}, path={}, actor={}, correlation_id={}",
                    accountNotActive ? "ACCOUNT_NOT_ACTIVE" : "FORBIDDEN",
                    LogSanitizer.sanitize(method),
                    LogSanitizer.sanitize(boundedPath),
                    LogSanitizer.sanitize(actorId),
                    LogSanitizer.sanitize(correlationId)
            );
        } else {
            recordDenied(auth, method, boundedPath, resourceId, actorId, actorRole, actorRealm, correlationId, traceId,
                    accountNotActive ? "Account is not active" : "Insufficient permissions");
        }

        response.setStatus(HttpStatus.FORBIDDEN.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        ProblemDetail problem = accountNotActive
                ? ProblemDetails.of(
                        HttpStatus.FORBIDDEN,
                        "ACCOUNT_NOT_ACTIVE",
                        "Account Not Active",
                        "The account is not active",
                        correlationId
                )
                : ProblemDetails.of(
                        HttpStatus.FORBIDDEN,
                        "FORBIDDEN",
                        "Forbidden",
                        "Access denied",
                        correlationId
                );
        objectMapper.writeValue(response.getWriter(), problem);
    }

    private void recordDenied(
            Authentication authentication,
            String method,
            String boundedPath,
            String resourceId,
            String actorId,
            String actorRole,
            String actorRealm,
            String correlationId,
            String traceId,
            String reason
    ) {
        try {
            AuditLogEntry.Builder builder = AuditLogEntry.builder();
            if (authentication != null && authentication.getDetails() instanceof AuthenticatedActor actor) {
                builder.actor(actor);
            }
            AuditLogEntry entry = builder
                    .actorId(actorId.isBlank() ? "unknown" : actorId)
                    .actorRole(actorRole.isBlank() ? "NONE" : actorRole)
                    .actorRealm(actorRealm.isBlank() ? "unknown" : actorRealm)
                    .action("HTTP_ACCESS_DENIED")
                    .resourceType("http_endpoint")
                    .resourceId(resourceId.isBlank() ? "UNKNOWN" : resourceId)
                    .reason(reason)
                    .metadata(Map.of("method", method, "path", boundedPath))
                    .correlationId(correlationId)
                    .traceId(traceId)
                    .build();
            auditLogWriter.recordDenied(entry);
        } catch (RuntimeException ex) {
            auditWriteFailedCounter.increment();
            log.error(
                    "AUDIT_WRITE_FAILURE: failed to persist DENIED audit log for {} {} (actor={}, correlation_id={})",
                    LogSanitizer.sanitize(method),
                    LogSanitizer.sanitize(boundedPath),
                    LogSanitizer.sanitize(actorId),
                    LogSanitizer.sanitize(correlationId),
                    ex
            );
        }
    }

    static String sanitizeAndTruncate(String raw, int maxLength) {
        if (raw == null || raw.isEmpty() || maxLength <= 0) {
            return "";
        }
        String cleaned = raw.replace("\u0000", "").replace("\r", "").replace("\n", "");
        if (cleaned.length() <= maxLength) {
            return cleaned;
        }
        int end = maxLength;
        if (Character.isHighSurrogate(cleaned.charAt(end - 1))) {
            end--;
        }
        return cleaned.substring(0, end);
    }
}

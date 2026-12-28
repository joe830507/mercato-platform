package io.github.joe830507.mercato.iam.internal.security;

import io.github.joe830507.mercato.iam.internal.web.ProblemDetails;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import tools.jackson.databind.ObjectMapper;

/**
 * Returns an RFC 9457 {@code application/problem+json} response:
 * <ul>
 *     <li>{@code 503 SERVICE_UNAVAILABLE} when verification keys / JWKS are unavailable (fail-closed).</li>
 *     <li>{@code 401 UNAUTHENTICATED} when credentials are missing, expired, tampered, or invalid.</li>
 * </ul>
 * Intentionally does NOT write to {@code mercato_iam.audit_logs} (to prevent unauthenticated DB
 * flooding); instead emits structured logs and increments {@value #AUTH_FAILURE_METRIC}.
 */
public class MercatoAuthenticationEntryPoint implements AuthenticationEntryPoint {

    public static final String AUTH_FAILURE_METRIC = "mercato_iam_auth_failures_total";

    private static final Logger log = LoggerFactory.getLogger(MercatoAuthenticationEntryPoint.class);

    private final ObjectMapper objectMapper;
    private final Counter authFailureCounter;

    public MercatoAuthenticationEntryPoint(ObjectMapper objectMapper, MeterRegistry meterRegistry) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        Objects.requireNonNull(meterRegistry, "meterRegistry must not be null");
        this.authFailureCounter = Counter.builder(AUTH_FAILURE_METRIC)
                .description("Total number of authentication failures")
                .register(meterRegistry);
    }

    @Override
    public void commence(
            HttpServletRequest request,
            HttpServletResponse response,
            AuthenticationException authException
    ) throws IOException {
        String correlationId = CorrelationIdFilter.resolve(request);
        authFailureCounter.increment();

        boolean keysUnavailable = authException instanceof AuthenticationServiceException;
        HttpStatus status = keysUnavailable ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.UNAUTHORIZED;
        String code = keysUnavailable ? "SERVICE_UNAVAILABLE" : "UNAUTHENTICATED";
        String title = keysUnavailable ? "Service Unavailable" : "Unauthenticated";
        String detail = keysUnavailable
                ? "Token verification keys are currently unavailable"
                : "Authentication is required";

        if (keysUnavailable) {
            log.error(
                    "JWT verification keys unavailable (fail-closed 503): method={}, path={}, correlationId={}",
                    request.getMethod(),
                    request.getRequestURI(),
                    correlationId
            );
        } else {
            log.warn(
                    "Authentication failed: method={}, path={}, correlationId={}, reason={}",
                    request.getMethod(),
                    request.getRequestURI(),
                    correlationId,
                    authException != null ? authException.getClass().getSimpleName() : "unknown"
            );
        }

        response.setStatus(status.value());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        ProblemDetail problem = ProblemDetails.of(status, code, title, detail, correlationId);
        objectMapper.writeValue(response.getWriter(), problem);
    }
}

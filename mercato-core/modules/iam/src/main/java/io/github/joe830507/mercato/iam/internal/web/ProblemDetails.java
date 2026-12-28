package io.github.joe830507.mercato.iam.internal.web;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;

/**
 * Factory for unified RFC 9457 {@link ProblemDetail} payloads with Mercato extension properties
 * ({@code code}, {@code correlationId}, {@code details}).
 */
public final class ProblemDetails {

    private static final String TYPE_PREFIX = "https://mercato.dev/problems/";

    private ProblemDetails() {
    }

    public static ProblemDetail of(
            HttpStatus status,
            String code,
            String title,
            String detail,
            String correlationId
    ) {
        return of(status, code, title, detail, correlationId, Map.of());
    }

    public static ProblemDetail of(
            HttpStatus status,
            String code,
            String title,
            String detail,
            String correlationId,
            Map<String, Object> details
    ) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setTitle(title);
        problem.setType(URI.create(TYPE_PREFIX + code.toLowerCase(Locale.ROOT).replace('_', '-')));
        problem.setProperty("code", code);
        problem.setProperty("correlationId", correlationId);
        problem.setProperty("details", details != null ? details : Map.of());
        return problem;
    }
}

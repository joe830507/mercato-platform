package io.github.joe830507.mercato.iam.internal.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Ensures every HTTP request has a correlation ID in request attributes, response headers, and SLF4J MDC.
 */
public class CorrelationIdFilter extends OncePerRequestFilter {

    public static final String HEADER_NAME = "X-Correlation-Id";
    public static final String REQUEST_ATTRIBUTE = CorrelationIdFilter.class.getName() + ".CORRELATION_ID";
    public static final String MDC_KEY = "correlation_id";
    private static final int MAX_LENGTH = 128;

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String incoming = request.getHeader(HEADER_NAME);
        String correlationId = sanitizeOrGenerate(incoming);

        request.setAttribute(REQUEST_ATTRIBUTE, correlationId);
        response.setHeader(HEADER_NAME, correlationId);
        MDC.put(MDC_KEY, correlationId);
        try {
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(MDC_KEY);
        }
    }

    public static String resolve(HttpServletRequest request) {
        if (request != null) {
            Object attr = request.getAttribute(REQUEST_ATTRIBUTE);
            if (attr instanceof String s && !s.isBlank()) {
                return s;
            }
            String header = request.getHeader(HEADER_NAME);
            if (header != null && !header.isBlank()) {
                return sanitizeOrGenerate(header);
            }
        }
        String mdc = MDC.get(MDC_KEY);
        if (mdc != null && !mdc.isBlank()) {
            return mdc;
        }
        return "req_" + UUID.randomUUID();
    }

    private static String sanitizeOrGenerate(String raw) {
        if (raw == null || raw.isBlank()) {
            return "req_" + UUID.randomUUID();
        }
        String trimmed = raw.trim().replaceAll("[\\r\\n]", "");
        if (trimmed.isEmpty()) {
            return "req_" + UUID.randomUUID();
        }
        return trimmed.length() > MAX_LENGTH ? trimmed.substring(0, MAX_LENGTH) : trimmed;
    }
}

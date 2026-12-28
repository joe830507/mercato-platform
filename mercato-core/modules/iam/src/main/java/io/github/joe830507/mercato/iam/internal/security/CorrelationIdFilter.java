package io.github.joe830507.mercato.iam.internal.security;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Ensures every HTTP request has a validated correlation ID in request attributes, response headers,
 * and SLF4J MDC. Untrusted or malformed incoming {@code X-Correlation-Id} headers are replaced
 * with an auto-generated ID and never reflected back.
 */
public class CorrelationIdFilter extends OncePerRequestFilter {

    public static final String HEADER_NAME = "X-Correlation-Id";
    public static final String REQUEST_ATTRIBUTE = CorrelationIdFilter.class.getName() + ".CORRELATION_ID";
    public static final String MDC_KEY = "correlation_id";
    private static final Pattern VALID_PATTERN = Pattern.compile("^[A-Za-z0-9._-]{1,128}$");

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String incoming = request.getHeader(HEADER_NAME);
        String correlationId = validateOrGenerate(incoming);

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
            if (attr instanceof String s && isValid(s)) {
                return s;
            }
            String header = request.getHeader(HEADER_NAME);
            if (isValid(header)) {
                return header;
            }
        }
        String mdc = MDC.get(MDC_KEY);
        if (isValid(mdc)) {
            return mdc;
        }
        return generate();
    }

    public static boolean isValid(String candidate) {
        return candidate != null && VALID_PATTERN.matcher(candidate).matches();
    }

    private static String validateOrGenerate(String raw) {
        return isValid(raw) ? raw : generate();
    }

    private static String generate() {
        return "req_" + UUID.randomUUID();
    }
}

package io.github.joe830507.mercato.libs.observability;

import java.util.UUID;
import java.util.regex.Pattern;
import org.slf4j.MDC;

/** Identifies one request across responses, logs and events. */
public final class CorrelationId {

    /** Whoever receives a request puts its ID here for the time it is processed. */
    public static final String MDC_KEY = "correlation_id";

    public static final String HEADER_NAME = "X-Correlation-Id";

    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9._-]{1,128}");

    private CorrelationId() {
    }

    /** The current request's ID, or a new one outside of any request. */
    public static String current() {
        String current = MDC.get(MDC_KEY);
        return current == null || current.isBlank() ? generate() : current;
    }

    /** Whether an ID received from outside may be used and echoed back. */
    public static boolean isValid(String candidate) {
        return candidate != null && VALID.matcher(candidate).matches();
    }

    public static String generate() {
        return "req_" + UUID.randomUUID();
    }
}

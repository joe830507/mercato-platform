package io.github.joe830507.mercato.libs.observability;

import java.util.UUID;
import org.slf4j.MDC;

/** Identifies one request across responses, logs and events. */
public final class CorrelationId {

    /** Whoever receives a request puts its ID here for the time it is processed. */
    public static final String MDC_KEY = "correlation_id";

    private CorrelationId() {
    }

    /** The current request's ID, or a new one outside of any request. */
    public static String current() {
        String current = MDC.get(MDC_KEY);
        return current == null || current.isBlank() ? "req_" + UUID.randomUUID() : current;
    }
}
